package de.steppicrew.kerf.export

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import de.steppicrew.kerf.R
import de.steppicrew.kerf.exports
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Keeps an export alive while the user is elsewhere: a foreground service whose notification shows
 * the progress with Cancel. The work itself runs in [Exports]; this only holds the process in the
 * foreground and mirrors the state. When the export ends, the service stops, and if no Kerf screen
 * is in front a notification says where the video is (tap to open) or why it failed.
 */
class ExportService : Service() {
    private val scope = MainScope()
    private var shownPercent = -1
    private var lastStartId = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        lastStartId = startId
        when {
            intent?.action == ACTION_CANCEL -> exports.cancel()
            // Android restarts a service whose process it killed, but the export died with the process:
            // nothing to show, and a foreground start from the background would be refused anyway.
            exports.state.value !is ExportState.Running || !goForeground() -> stopSelf(startId)
            shownPercent < 0 -> {
                shownPercent = 0
                scope.launch { exports.state.collect(::show) }
            }
        }
        return START_NOT_STICKY
    }

    /** False if Android refuses the foreground start (Android 12+, when the app is in the background). */
    private fun goForeground(): Boolean {
        createChannel()
        return try {
            // Not ServiceCompat: it drops types newer than it knows, and media processing became "none".
            startForeground(PROGRESS_ID, progress(0f), serviceType())
            true
        } catch (e: IllegalStateException) {
            // ForegroundServiceStartNotAllowedException; the export still runs while the process lives.
            Log.w("Kerf", "Export runs without a foreground service", e)
            false
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun show(state: ExportState) {
        when (state) {
            is ExportState.Running -> {
                // Whole percents: notifications are rate-limited, and finer steps show no difference.
                val percent = (state.progress * PERCENT).toInt()
                if (percent != shownPercent) {
                    shownPercent = percent
                    notify(PROGRESS_ID, progress(state.progress))
                }
            }
            is ExportState.Done -> finish(if (exports.screenVisible) null else done(state))
            is ExportState.Failed -> finish(if (exports.screenVisible) null else failed(state))
            ExportState.Idle -> finish(null)
        }
    }

    private fun finish(result: Notification?) {
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        result?.let { notify(RESULT_ID, it) }
        // Not a plain stopSelf(): an export started meanwhile keeps the service.
        stopSelf(lastStartId)
    }

    @Suppress("MissingPermission") // Without the notification permission Android drops it silently.
    private fun notify(
        id: Int,
        notification: Notification,
    ) {
        if (NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            NotificationManagerCompat.from(this).notify(id, notification)
        }
    }

    private fun builder() =
        NotificationCompat
            .Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_export)
            .setContentIntent(openApp())

    private fun progress(progress: Float): Notification =
        builder()
            .setContentTitle(getString(R.string.export_running))
            .setProgress(PERCENT, (progress * PERCENT).toInt(), false)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .addAction(0, getString(R.string.cancel), cancelIntent())
            .build()

    private fun done(state: ExportState.Done): Notification {
        val view =
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(state.uri, state.mimeType)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return builder()
            .setContentTitle(getString(R.string.export_done))
            .setContentText(getString(R.string.export_saved_to))
            .setStyle(NotificationCompat.BigTextStyle().bigText(getString(R.string.export_saved_to)))
            .setContentIntent(PendingIntent.getActivity(this, 0, view, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .setAutoCancel(true)
            .build()
    }

    private fun failed(state: ExportState.Failed): Notification {
        val message = getString(state.reason.message)
        return builder()
            .setContentTitle(getString(R.string.export_failed))
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setAutoCancel(true)
            .build()
    }

    private fun openApp(): PendingIntent? =
        packageManager.getLaunchIntentForPackage(packageName)?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE)
        }

    private fun cancelIntent(): PendingIntent =
        PendingIntent.getService(
            this,
            0,
            Intent(this, ExportService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_IMMUTABLE,
        )

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL, getString(R.string.export_channel), NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    companion object {
        private const val CHANNEL = "export"
        private const val PROGRESS_ID = 1
        private const val RESULT_ID = 2
        private const val PERCENT = 100
        private const val ACTION_CANCEL = "de.steppicrew.kerf.export.CANCEL"

        fun start(context: Context) = ContextCompat.startForegroundService(context, Intent(context, ExportService::class.java))

        /** Media processing where Android has it (15+); before, data sync, which covers local file processing. */
        private fun serviceType(): Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            } else {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            }
    }
}

/** The message that explains a failed export. */
val ExportError.message: Int
    get() =
        when (this) {
            ExportError.UNSUPPORTED -> R.string.export_error_unsupported
            ExportError.INCOMPATIBLE -> R.string.export_error_incompatible
            ExportError.WRITE_FAILED -> R.string.export_error_write
            ExportError.SMART_CUT -> R.string.export_error_smart_cut
            ExportError.FOLDER -> R.string.export_error_folder
        }

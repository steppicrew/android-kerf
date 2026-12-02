package de.steppicrew.kerf

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.content.IntentCompat
import de.steppicrew.kerf.export.ExportViewModel
import de.steppicrew.kerf.ui.EditorViewModel
import de.steppicrew.kerf.ui.KerfApp

class MainActivity : ComponentActivity() {
    private val viewModel: EditorViewModel by viewModels()
    private val exportViewModel: ExportViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Only on a fresh start: after a configuration change the ViewModel already has the video.
        if (savedInstanceState == null) {
            intent.videoUri()?.let(viewModel::open)
            DebugIntents.handle(this, intent, viewModel, exportViewModel)
        }
        setContent { KerfApp(viewModel, exportViewModel) }
    }

    override fun onStart() {
        super.onStart()
        exports.screenVisible = true
    }

    override fun onStop() {
        super.onStop()
        exports.screenVisible = false
        // Keeps the playhead too, which is not saved while it moves.
        viewModel.save()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.videoUri()?.let(viewModel::open)
        DebugIntents.handle(this, intent, viewModel, exportViewModel)
    }

    private fun Intent.videoUri(): Uri? =
        when (action) {
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(this, Intent.EXTRA_STREAM, Uri::class.java)
            Intent.ACTION_VIEW -> data
            else -> null
        }
}

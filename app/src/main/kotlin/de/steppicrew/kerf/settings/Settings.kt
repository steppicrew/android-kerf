package de.steppicrew.kerf.settings

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private val Context.settingsStore by preferencesDataStore("settings")
private val SMART_CUT = booleanPreferencesKey("smart_cut")
private val EXPORT_FOLDER = stringPreferencesKey("export_folder")
private val TOUR_DONE = booleanPreferencesKey("tour_done")

/** The user's choices that hold for every video, kept across restarts. */
class Settings(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val _smartCut = MutableStateFlow(false)

    /** Smart cut switched on: cuts may start at any frame (needs Pro and a video that allows it). */
    val smartCut: StateFlow<Boolean> = _smartCut.asStateFlow()

    private val _exportFolder = MutableStateFlow<Uri?>(null)

    /** The folder exports go to (a document tree the user picked), or null for Movies/Kerf. */
    val exportFolder: StateFlow<Uri?> = _exportFolder.asStateFlow()

    private var tourDone = false

    private val loaded =
        scope.launch {
            val stored = context.settingsStore.data.first()
            tourDone = stored[TOUR_DONE] ?: false
            _smartCut.value = stored[SMART_CUT] ?: false
            _exportFolder.value = stored[EXPORT_FOLDER]?.let(Uri::parse)
        }

    /** [smartCut] once the stored value is read. */
    suspend fun smartCutNow(): Boolean {
        loaded.join()
        return _smartCut.value
    }

    /**
     * Exports go to [tree] from now on (null: Movies/Kerf again). Kerf keeps write access to it
     * across restarts; the previous folder's access is given back.
     */
    fun setExportFolder(tree: Uri?) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val previous = _exportFolder.value
        if (tree != null) context.contentResolver.takePersistableUriPermission(tree, flags)
        if (previous != null && previous != tree) runCatching { context.contentResolver.releasePersistableUriPermission(previous, flags) }
        _exportFolder.value = tree
        scope.launch {
            loaded.join()
            context.settingsStore.edit { if (tree != null) it[EXPORT_FOLDER] = tree.toString() else it.remove(EXPORT_FOLDER) }
        }
    }

    /** Whether the tour was shown to the end or skipped, once the stored value is read. */
    suspend fun tourDoneNow(): Boolean {
        loaded.join()
        return tourDone
    }

    fun setTourDone() {
        tourDone = true
        scope.launch {
            loaded.join()
            context.settingsStore.edit { it[TOUR_DONE] = true }
        }
    }

    fun setSmartCut(on: Boolean) {
        _smartCut.value = on
        scope.launch {
            loaded.join()
            context.settingsStore.edit { it[SMART_CUT] = on }
        }
    }
}

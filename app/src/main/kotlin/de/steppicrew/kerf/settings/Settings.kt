package de.steppicrew.kerf.settings

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private val Context.settingsStore by preferencesDataStore("settings")
private val SMART_CUT = booleanPreferencesKey("smart_cut")

/** The user's choices that hold for every video, kept across restarts. */
class Settings(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val _smartCut = MutableStateFlow(false)

    /** Smart cut switched on: cuts may start at any frame (needs Pro and a video that allows it). */
    val smartCut: StateFlow<Boolean> = _smartCut.asStateFlow()

    private val loaded =
        scope.launch {
            _smartCut.value = context.settingsStore.data.first()[SMART_CUT] ?: false
        }

    /** [smartCut] once the stored value is read. */
    suspend fun smartCutNow(): Boolean {
        loaded.join()
        return _smartCut.value
    }

    fun setSmartCut(on: Boolean) {
        _smartCut.value = on
        scope.launch {
            loaded.join()
            context.settingsStore.edit { it[SMART_CUT] = on }
        }
    }
}

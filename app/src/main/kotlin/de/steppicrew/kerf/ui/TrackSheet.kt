package de.steppicrew.kerf.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import de.steppicrew.kerf.R
import de.steppicrew.kerf.billing.ProLabel
import de.steppicrew.kerf.export.TrackChoice
import de.steppicrew.kerf.mp4.StreamInfo
import de.steppicrew.kerf.mp4.StreamKind
import java.util.Locale

/**
 * Which audio and subtitle tracks to keep when saving; all are ticked at first. Without Pro
 * ([locked]) the sheet still shows them, but changing one opens the paywall and all are kept.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackSheet(
    choice: TrackChoice,
    locked: Boolean,
    onShowPro: () -> Unit,
    onSave: (drop: Set<Int>) -> Unit,
    onDismiss: () -> Unit,
) {
    var drop by remember(choice) { mutableStateOf(emptySet<Int>()) }
    // Fully open: the Save button is at the bottom, and a half-open sheet would hide it.
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.tracks_title), style = MaterialTheme.typography.titleLarge)
                if (locked) ProLabel()
            }
            if (locked) Text(stringResource(R.string.tracks_pro_hint), style = MaterialTheme.typography.bodyMedium)
            for ((kind, heading) in listOf(StreamKind.AUDIO to R.string.tracks_audio, StreamKind.SUBTITLE to R.string.tracks_subtitles)) {
                val streams = choice.streams.filter { it.kind == kind }
                if (streams.isEmpty()) continue
                Text(stringResource(heading), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(top = 8.dp))
                for (stream in streams) {
                    TrackRow(stream, keep = stream.track !in drop) { keep ->
                        if (locked) onShowPro() else drop = if (keep) drop - stream.track else drop + stream.track
                    }
                }
            }
            if (choice.laterHaveMore) {
                Text(stringResource(R.string.tracks_later_left_out), style = MaterialTheme.typography.bodySmall)
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
                Button(onClick = { onSave(drop) }) { Text(stringResource(R.string.export)) }
            }
        }
    }
}

@Composable
private fun TrackRow(
    stream: StreamInfo,
    keep: Boolean,
    onChange: (Boolean) -> Unit,
) {
    val locale = LocalConfiguration.current.locales[0]
    Row(
        Modifier.fillMaxWidth().toggleable(value = keep, role = Role.Checkbox, onValueChange = onChange),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(checked = keep, onCheckedChange = null)
        Column(Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp)) {
            Text(languageName(stream.language, locale) ?: stringResource(R.string.track_language_unknown))
            val details = listOfNotNull(stream.codec, stream.channels?.let { channelsLabel(it) }, stream.name)
            Text(details.joinToString(" · "), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun channelsLabel(channels: Int): String =
    when (channels) {
        1 -> stringResource(R.string.track_mono)
        2 -> stringResource(R.string.track_stereo)
        SURROUND_5_1 -> "5.1"
        SURROUND_7_1 -> "7.1"
        else -> stringResource(R.string.track_channels, channels)
    }

private const val SURROUND_5_1 = 6
private const val SURROUND_7_1 = 8

/** Matroska files often use ISO 639-2/B codes, which Java's Locale does not know; these are their /T twins. */
private val BIBLIOGRAPHIC =
    mapOf(
        "ger" to "de",
        "fre" to "fr",
        "dut" to "nl",
        "chi" to "zh",
        "cze" to "cs",
        "gre" to "el",
        "per" to "fa",
        "rum" to "ro",
        "slo" to "sk",
        "alb" to "sq",
        "arm" to "hy",
        "baq" to "eu",
        "bur" to "my",
        "geo" to "ka",
        "ice" to "is",
        "mac" to "mk",
        "mao" to "mi",
        "may" to "ms",
        "tib" to "bo",
        "wel" to "cy",
    )

/** ISO 639-2/T codes ("deu") to the two-letter ones Locale reliably names ("de"). */
private val TERMINOLOGIC: Map<String, String> by lazy {
    Locale.getISOLanguages().associateBy { runCatching { Locale.forLanguageTag(it).isO3Language }.getOrDefault("") }
}

/** [code] (ISO 639-2 or BCP 47) as a language name in [locale], e.g. "ger" → "Deutsch"; the code if unknown. */
internal fun languageName(
    code: String?,
    locale: Locale,
): String? {
    if (code.isNullOrBlank()) return null
    val lower = code.lowercase(Locale.ROOT)
    val tag = BIBLIOGRAPHIC[lower] ?: TERMINOLOGIC[lower] ?: code
    val name = Locale.forLanguageTag(tag).getDisplayName(locale)
    val known = name.isNotBlank() && !name.equals(tag, ignoreCase = true)
    return if (known) name.replaceFirstChar { it.titlecase(locale) } else code
}

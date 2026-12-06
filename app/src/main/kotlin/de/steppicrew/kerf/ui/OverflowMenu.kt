package de.steppicrew.kerf.ui

import android.widget.Toast
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.steppicrew.kerf.DebugFlags
import de.steppicrew.kerf.R
import de.steppicrew.kerf.billing.ProLabel
import de.steppicrew.kerf.billing.RestoreResult
import de.steppicrew.kerf.entitlement
import kotlinx.coroutines.launch

/** Everything beyond the main actions: closing the video, joining, smart cut, Kerf Pro, restoring it, and debug switches. */
@Composable
fun OverflowMenu(
    smartCut: Boolean,
    onShowPro: () -> Unit,
    onClose: () -> Unit,
    onAppend: () -> Unit,
    onSmartCut: (Boolean) -> Unit,
    onTour: () -> Unit,
) {
    val context = LocalContext.current
    val entitlement = context.entitlement
    val pro by entitlement.state.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf(false) }
    val chooseExportFolder = rememberExportFolderChooser()
    Box {
        IconButton(onClick = { open = true }) {
            Icon(painterResource(R.drawable.ic_more), stringResource(R.string.more))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            MenuAction(R.string.menu_close, close = { open = false }, action = onClose)
            DropdownMenuItem(
                text = { Text(stringResource(R.string.menu_append)) },
                // Joining needs Pro; without it, the paywall opens instead of the picker.
                trailingIcon = { if (!pro.isPro) ProLabel() },
                onClick = {
                    open = false
                    if (pro.isPro) onAppend() else onShowPro()
                },
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.menu_smart_cut)) },
                // Pro: without it, the paywall opens instead of switching it on.
                trailingIcon = { if (pro.isPro) Checkbox(checked = smartCut, onCheckedChange = null) else ProLabel() },
                onClick = {
                    open = false
                    onSmartCut(!smartCut)
                },
            )
            MenuAction(R.string.menu_export_folder, close = { open = false }, action = chooseExportFolder)
            DropdownMenuItem(
                text = { Text(stringResource(if (pro.isPro) R.string.menu_pro_unlocked else R.string.menu_pro)) },
                onClick = {
                    open = false
                    onShowPro()
                },
            )
            RestoreItem(onDone = { open = false })
            MenuAction(R.string.menu_tour, close = { open = false }, action = onTour)
            if (DebugFlags.CAN_FAKE_PRO) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.menu_fake_pro)) },
                    trailingIcon = { Checkbox(checked = pro.fake, onCheckedChange = null) },
                    onClick = { entitlement.setFake(!pro.fake) },
                )
            }
        }
    }
}

/** "Restore purchase": asks Google Play again and says what it found. */
@Composable
private fun RestoreItem(onDone: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    DropdownMenuItem(
        text = { Text(stringResource(R.string.menu_restore)) },
        onClick = {
            onDone()
            scope.launch {
                val message =
                    when (context.entitlement.refresh()) {
                        RestoreResult.RESTORED -> R.string.restore_done
                        RestoreResult.NOT_FOUND -> R.string.restore_none
                        RestoreResult.UNAVAILABLE -> R.string.restore_unavailable
                    }
                Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            }
        },
    )
}

/** A menu entry that closes the menu, then does [action]. */
@Composable
private fun MenuAction(
    @StringRes text: Int,
    close: () -> Unit,
    action: () -> Unit,
) = DropdownMenuItem(
    text = { Text(stringResource(text)) },
    onClick = {
        close()
        action()
    },
)

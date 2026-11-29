package de.steppicrew.kerf.billing

import androidx.activity.compose.LocalActivity
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.steppicrew.kerf.R
import de.steppicrew.kerf.entitlement
import kotlinx.coroutines.launch

/** The paywall: what Kerf Pro is and its one-time price, with Buy; or that it is unlocked or pending. */
@Composable
fun ProDialog(onDismiss: () -> Unit) {
    val entitlement = LocalContext.current.entitlement
    val state by entitlement.state.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    val scope = rememberCoroutineScope()
    val price = state.price
    val canBuy = !state.isPro && !state.pending && price != null && activity != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.pro_title)) },
        text = {
            val message =
                when {
                    state.isPro -> stringResource(R.string.pro_unlocked)
                    state.pending -> stringResource(R.string.pro_pending)
                    price == null -> stringResource(R.string.pro_explain, stringResource(R.string.pro_price_unknown))
                    else -> stringResource(R.string.pro_explain, price)
                }
            Text(message)
        },
        confirmButton = {
            if (canBuy) {
                TextButton(onClick = {
                    scope.launch { entitlement.buy(activity) }
                    onDismiss()
                }) { Text(stringResource(R.string.pro_buy, price)) }
            } else {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.ok)) }
            }
        },
        dismissButton = if (canBuy) ({ TextButton(onClick = onDismiss) { Text(stringResource(R.string.pro_not_now)) } }) else null,
    )
}

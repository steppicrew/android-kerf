package de.steppicrew.kerf.billing

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.steppicrew.kerf.R
import de.steppicrew.kerf.entitlement

/** True while Kerf Pro is not owned: locked features then show [ProBadge]. */
@Composable
fun proLocked(): Boolean {
    val pro by LocalContext.current.entitlement.state
        .collectAsStateWithLifecycle()
    return !pro.isPro
}

/**
 * A small "Pro" mark on a feature that needs Kerf Pro, shown only while Pro is not owned. The
 * feature stays usable: trying it opens the paywall, never in the middle of an edit or export.
 */
@Composable
fun ProBadge(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    if (!proLocked()) {
        Box(modifier) { content() }
        return
    }
    BadgedBox(badge = { ProLabel() }, modifier = modifier) { content() }
}

/** The "Pro" mark on its own, e.g. beside a menu entry. */
@Composable
fun ProLabel() {
    Badge(containerColor = MaterialTheme.colorScheme.tertiary, contentColor = MaterialTheme.colorScheme.onTertiary) {
        Text(stringResource(R.string.pro_badge))
    }
}

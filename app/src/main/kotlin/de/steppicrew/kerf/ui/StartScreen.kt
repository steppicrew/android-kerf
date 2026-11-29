package de.steppicrew.kerf.ui

import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import de.steppicrew.kerf.R
import de.steppicrew.kerf.project.Project
import de.steppicrew.kerf.projects

/** No video open: the open button, and below it the recent projects to continue. */
@Composable
fun StartScreen(
    onOpen: () -> Unit,
    onContinue: (Project) -> Unit,
) {
    val store = LocalContext.current.projects
    val recent by store.recent.collectAsStateWithLifecycle()
    Column(
        Modifier.fillMaxSize().padding(top = 48.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(24.dp),
    ) {
        Button(onClick = onOpen) { Text(stringResource(R.string.open_video)) }
        if (recent.isNotEmpty()) {
            Text(
                stringResource(R.string.recent_title),
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
            )
            LazyColumn(Modifier.fillMaxWidth()) {
                items(recent, key = { it.uri }) { project ->
                    RecentProject(project, onClick = { onContinue(project) }, onForget = { store.forget(project.uri) })
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun RecentProject(
    project: Project,
    onClick: () -> Unit,
    onForget: () -> Unit,
) {
    val edited =
        if (project.resultUs < project.durationUs) {
            stringResource(R.string.recent_result, formatDurationUs(project.resultUs), formatDurationUs(project.durationUs))
        } else {
            formatDurationUs(project.durationUs)
        }
    val now = System.currentTimeMillis()
    val ago =
        if (now - project.savedAt < DateUtils.MINUTE_IN_MILLIS) {
            stringResource(R.string.recent_just_now)
        } else {
            DateUtils.getRelativeTimeSpanString(project.savedAt, now, DateUtils.MINUTE_IN_MILLIS)
        }
    ListItem(
        headlineContent = { Text(project.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = { Text("$edited · $ago") },
        trailingContent = {
            IconButton(onClick = onForget) {
                Icon(painterResource(R.drawable.ic_delete_mark), stringResource(R.string.recent_forget))
            }
        },
        modifier = Modifier.clickable(onClick = onClick),
    )
}

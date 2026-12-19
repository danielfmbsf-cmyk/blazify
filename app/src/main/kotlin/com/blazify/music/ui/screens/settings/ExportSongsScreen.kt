/**
 * Blazify Project (C) 2026
 * Licensed under GPL-3.0 | See NOTICE for contributors
 */

package com.blazify.music.ui.screens.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavController
import com.blazify.music.LocalDatabase
import com.blazify.music.LocalPlayerAwareWindowInsets
import com.blazify.music.R
import com.blazify.music.db.entities.Song
import com.blazify.music.ui.component.IconButton
import com.blazify.music.ui.utils.backToMain
import com.blazify.music.utils.ExportItem
import com.blazify.music.utils.ExportState
import com.blazify.music.utils.ExportStatus
import com.blazify.music.utils.SongExporter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Lists the downloaded songs to pick which ones to save to Music/Blazify, and shows how the
 * save is going: the whole batch at the top, each song's own status in its row.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExportSongsScreen(navController: NavController) {
    val context = LocalContext.current
    val database = LocalDatabase.current
    val songs by database.downloadedSongsByNameAsc().collectAsStateWithLifecycle(initialValue = emptyList())
    val exportState by SongExporter.state.collectAsStateWithLifecycle()

    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(setOf<String>()) }
    var savedNames by remember { mutableStateOf(setOf<String>()) }

    // Which songs are already in the folder, read again each time one more finishes.
    LaunchedEffect(exportState.savedCount, songs.size) {
        savedNames = withContext(Dispatchers.IO) { SongExporter.savedFileNames(context) }
    }

    val visibleSongs = remember(songs, query) {
        val q = query.trim()
        if (q.isEmpty()) {
            songs
        } else {
            songs.filter { song ->
                song.song.title.contains(q, ignoreCase = true) ||
                    SongExporter.artistNames(song).contains(q, ignoreCase = true)
            }
        }
    }
    val itemsById = remember(exportState) { exportState.items.associateBy { it.id } }
    val allVisibleSelected = visibleSongs.isNotEmpty() && visibleSongs.all { it.id in selected }

    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(
                LocalPlayerAwareWindowInsets.current.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom),
            ),
    ) {
        Spacer(Modifier.windowInsetsPadding(LocalPlayerAwareWindowInsets.current.only(WindowInsetsSides.Top)))

        if (exportState.items.isNotEmpty()) {
            ExportProgressCard(
                state = exportState,
                onCancel = { SongExporter.cancel() },
                onClear = { SongExporter.clearFinished() },
            )
        }

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            singleLine = true,
            placeholder = { Text(stringResource(R.string.export_search_hint)) },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp),
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable {
                    val ids = visibleSongs.map { it.id }
                    selected = if (allVisibleSelected) selected - ids.toSet() else selected + ids
                }
                .padding(horizontal = 8.dp),
        ) {
            Checkbox(
                checked = allVisibleSelected,
                onCheckedChange = { checked ->
                    val ids = visibleSongs.map { it.id }
                    selected = if (checked) selected + ids else selected - ids.toSet()
                },
            )
            Text(
                text = stringResource(R.string.export_select_all, visibleSongs.size),
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = {
                    selected = selected + visibleSongs
                        .filter { SongExporter.fileName(it) !in savedNames }
                        .map { it.id }
                },
            ) {
                Text(stringResource(R.string.export_select_unsaved))
            }
        }

        if (songs.isEmpty()) {
            Text(
                text = stringResource(R.string.export_none),
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(24.dp),
            )
        }

        LazyColumn(modifier = Modifier.weight(1f)) {
            items(visibleSongs, key = { it.id }) { song ->
                ExportSongRow(
                    song = song,
                    checked = song.id in selected,
                    item = itemsById[song.id],
                    alreadySaved = SongExporter.fileName(song) in savedNames,
                    onToggle = {
                        selected = if (song.id in selected) selected - song.id else selected + song.id
                    },
                )
            }
        }

        Button(
            enabled = selected.isNotEmpty(),
            onClick = {
                val toSave = songs.filter { it.id in selected }
                SongExporter.enqueue(context, toSave)
                selected = emptySet()
            },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
        ) {
            Text(stringResource(R.string.export_save_selected, selected.size))
        }
    }

    TopAppBar(
        title = { Text(stringResource(R.string.export_screen_title)) },
        navigationIcon = {
            IconButton(
                onClick = navController::navigateUp,
                onLongClick = navController::backToMain,
            ) {
                Icon(
                    painterResource(R.drawable.arrow_back),
                    contentDescription = null,
                )
            }
        },
    )
}

@Composable
private fun ExportProgressCard(
    state: ExportState,
    onCancel: () -> Unit,
    onClear: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val current = state.current
            Text(
                text = if (state.running) {
                    stringResource(
                        R.string.export_notification_progress,
                        (state.finishedCount + if (current != null) 1 else 0).coerceIn(1, state.total.coerceAtLeast(1)),
                        state.total,
                        state.overallPercent,
                    )
                } else {
                    stringResource(R.string.export_all_done, state.savedCount, state.failedCount)
                },
                style = MaterialTheme.typography.titleMedium,
            )
            LinearProgressIndicator(
                progress = { state.overallPercent / 100f },
                strokeCap = StrokeCap.Round,
                modifier = Modifier.fillMaxWidth(),
            )
            if (current != null) {
                Text(
                    text = "${current.artist} - ${current.title} (${current.progress}%)",
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = stringResource(R.string.export_background_hint),
                style = MaterialTheme.typography.bodySmall,
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                if (state.running) {
                    TextButton(onClick = onCancel) { Text(stringResource(android.R.string.cancel)) }
                } else {
                    TextButton(onClick = onClear) { Text(stringResource(R.string.export_clear)) }
                }
            }
        }
    }
}

@Composable
private fun ExportSongRow(
    song: Song,
    checked: Boolean,
    item: ExportItem?,
    alreadySaved: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = { onToggle() })
        Column(Modifier.weight(1f)) {
            Text(
                text = song.song.title,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = SongExporter.artistNames(song),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        ExportStatusLabel(item = item, alreadySaved = alreadySaved)
        Spacer(Modifier.width(8.dp))
    }
}

@Composable
private fun ExportStatusLabel(item: ExportItem?, alreadySaved: Boolean) {
    val colors = MaterialTheme.colorScheme
    val progress = item?.progress ?: 0
    when (item?.status) {
        ExportStatus.SAVING -> Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(
                progress = { progress / 100f },
                strokeWidth = 2.dp,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(6.dp))
            Text("$progress%", style = MaterialTheme.typography.labelMedium, color = colors.primary)
        }

        ExportStatus.WAITING ->
            Text(stringResource(R.string.export_status_waiting), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)

        ExportStatus.SAVED, ExportStatus.ALREADY_SAVED ->
            Text(stringResource(R.string.export_status_saved), style = MaterialTheme.typography.labelMedium, color = colors.primary)

        ExportStatus.NOT_DOWNLOADED ->
            Text(stringResource(R.string.export_status_incomplete), style = MaterialTheme.typography.labelMedium, color = colors.error)

        ExportStatus.FAILED ->
            Text(stringResource(R.string.export_status_failed), style = MaterialTheme.typography.labelMedium, color = colors.error)

        ExportStatus.CANCELED ->
            Text(stringResource(R.string.export_status_canceled), style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)

        null ->
            if (alreadySaved) {
                Text(stringResource(R.string.export_status_saved), style = MaterialTheme.typography.labelMedium, color = colors.primary)
            } else {
                Spacer(Modifier.height(1.dp))
            }
    }
}

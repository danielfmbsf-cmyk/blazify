/**
 * Blazify Project (C) 2026
 * Licensed under GPL-3.0 | See NOTICE for contributors
 */

package com.blazify.music.utils

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.blazify.music.R
import com.blazify.music.db.MusicDatabase
import com.blazify.music.db.entities.Song
import com.blazify.music.playback.DownloadUtil
import com.blazify.music.playback.SongExportService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class ExportStatus { WAITING, SAVING, SAVED, ALREADY_SAVED, NOT_DOWNLOADED, FAILED, CANCELED }

@Immutable
data class ExportItem(
    val id: String,
    val title: String,
    val artist: String,
    val status: ExportStatus,
    /** 0–100 while this song is being saved. */
    val progress: Int = 0,
)

@Immutable
data class ExportState(
    val items: List<ExportItem> = emptyList(),
    val running: Boolean = false,
) {
    val total: Int get() = items.size
    val finishedCount: Int get() = items.count { it.status != ExportStatus.WAITING && it.status != ExportStatus.SAVING }
    val savedCount: Int get() = items.count { it.status == ExportStatus.SAVED || it.status == ExportStatus.ALREADY_SAVED }
    val failedCount: Int get() = items.count { it.status == ExportStatus.FAILED || it.status == ExportStatus.NOT_DOWNLOADED }
    val current: ExportItem? get() = items.firstOrNull { it.status == ExportStatus.SAVING }

    /** The whole batch, 0–100, counting the song in progress by how far it has got. */
    val overallPercent: Int
        get() = if (total == 0) 0 else ((finishedCount * 100 + (current?.progress ?: 0)) / total).coerceIn(0, 100)
}

/**
 * Copies downloaded songs out of the app's private download cache into the shared
 * Music/Blazify folder, as ordinary .m4a files other apps can open.
 *
 * Songs are queued with [enqueue] and saved one at a time by [SongExportService], a
 * foreground service with a progress notification, so saving goes on with the app in the
 * background or the screen off. [state] holds every queued song with its status, for the
 * screen that lists them.
 *
 * A download is kept as cache spans of the stream YouTube served (usually Opus in WebM,
 * sometimes AAC in fragmented MP4). The bytes are first copied whole to a temporary file,
 * then Media3 Transformer writes them out as AAC in a plain MP4 container: Opus is
 * re-encoded, AAC is only remuxed. If that step fails the original stream is saved as is.
 */
@OptIn(UnstableApi::class)
object SongExporter {
    private const val TAG = "SongExporter"
    private val FOLDER = Environment.DIRECTORY_MUSIC + File.separator + "Blazify"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val songsById = ConcurrentHashMap<String, Song>()
    private var processJob: Job? = null

    private val _state = MutableStateFlow(ExportState())
    val state: StateFlow<ExportState> = _state.asStateFlow()

    /**
     * Adds [songs] to the queue and makes sure the service is saving. Songs already waiting
     * or being saved are not added twice. Returns how many were added.
     */
    fun enqueue(context: Context, songs: List<Song>): Int {
        val appContext = context.applicationContext
        if (!hasPermission(appContext)) {
            toast(appContext, appContext.getString(R.string.export_needs_permission))
            return 0
        }
        val active = _state.value.items
            .filter { it.status == ExportStatus.WAITING || it.status == ExportStatus.SAVING }
            .map { it.id }
            .toSet()
        val newSongs = songs.distinctBy { it.id }.filter { it.id !in active }
        if (newSongs.isEmpty()) return 0

        newSongs.forEach { songsById[it.id] = it }
        val newIds = newSongs.map { it.id }.toSet()
        _state.update { current ->
            // A new batch after the last one finished starts with a clean list.
            val base = if (current.running) current.items else emptyList()
            current.copy(
                running = true,
                items = base.filterNot { it.id in newIds } +
                    newSongs.map { ExportItem(it.id, it.song.title, artistNames(it), ExportStatus.WAITING) },
            )
        }
        try {
            ContextCompat.startForegroundService(appContext, Intent(appContext, SongExportService::class.java))
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Could not start the export service")
            cancel()
            toast(appContext, appContext.getString(R.string.export_song_failed))
            return 0
        }
        return newSongs.size
    }

    /** Stops the song in progress and drops the rest of the queue. */
    fun cancel() {
        synchronized(this) { processJob?.cancel() }
        markUnfinishedCanceled()
    }

    /** Clears the list of a finished batch. Does nothing while saving. */
    fun clearFinished() {
        _state.update { if (it.running) it else ExportState() }
    }

    /** Called by [SongExportService]. Starts working through the queue unless already doing so. */
    internal fun startProcessing(context: Context, downloadUtil: DownloadUtil, database: MusicDatabase) {
        synchronized(this) {
            if (processJob?.isActive == true) return
            val appContext = context.applicationContext
            val job = scope.launch { processQueue(appContext, downloadUtil, database) }
            processJob = job
            job.invokeOnCompletion { cause ->
                if (cause is CancellationException) {
                    markUnfinishedCanceled()
                } else if (_state.value.items.any { it.status == ExportStatus.WAITING }) {
                    // Songs added in the moment the loop was finishing.
                    _state.update { it.copy(running = true) }
                    startProcessing(appContext, downloadUtil, database)
                }
            }
        }
    }

    private suspend fun processQueue(context: Context, downloadUtil: DownloadUtil, database: MusicDatabase) {
        while (true) {
            var next: ExportItem? = null
            _state.update { current ->
                next = current.items.firstOrNull { it.status == ExportStatus.WAITING }
                if (next == null) current.copy(running = false) else current
            }
            val item = next ?: return

            updateItem(item.id) { it.copy(status = ExportStatus.SAVING, progress = 0) }
            val song = songsById[item.id] ?: runCatching { database.song(item.id).first() }.getOrNull()
            val status = if (song == null) {
                ExportStatus.FAILED
            } else {
                try {
                    exportOne(context, downloadUtil, song) { percent ->
                        updateItem(item.id) { if (it.status == ExportStatus.SAVING) it.copy(progress = percent) else it }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Export failed for ${item.id}")
                    ExportStatus.FAILED
                }
            }
            songsById.remove(item.id)
            updateItem(item.id) {
                it.copy(
                    status = status,
                    progress = if (status == ExportStatus.SAVED || status == ExportStatus.ALREADY_SAVED) 100 else it.progress,
                )
            }
        }
    }

    private fun updateItem(id: String, change: (ExportItem) -> ExportItem) {
        _state.update { current -> current.copy(items = current.items.map { if (it.id == id) change(it) else it }) }
    }

    private fun markUnfinishedCanceled() {
        _state.update { current ->
            current.copy(
                running = false,
                items = current.items.map {
                    if (it.status == ExportStatus.WAITING || it.status == ExportStatus.SAVING) {
                        it.copy(status = ExportStatus.CANCELED)
                    } else {
                        it
                    }
                },
            )
        }
        songsById.clear()
    }

    private suspend fun exportOne(
        context: Context,
        downloadUtil: DownloadUtil,
        song: Song,
        onProgress: (Int) -> Unit,
    ): ExportStatus {
        val id = song.id
        val displayName = fileName(song)
        if (alreadySaved(context, displayName)) return ExportStatus.ALREADY_SAVED

        val format = runCatching { downloadUtil.database.format(id).first() }.getOrNull()
        val isMp4 = format?.mimeType?.contains("mp4", ignoreCase = true) == true
        val sourceExtension = if (isMp4) "m4a" else "webm"

        val workDir = File(context.cacheDir, "song_export").apply { mkdirs() }
        val raw = File(workDir, "$id.$sourceExtension")
        val converted = File(workDir, "$id.out.m4a")
        try {
            // Copying out of the cache is quick; converting is most of the work.
            val copied = copyFromCache(downloadUtil.downloadCache, id, format?.contentLength, raw) { fraction ->
                onProgress((fraction * 10).toInt())
            }
            if (!copied) return ExportStatus.NOT_DOWNLOADED

            val convertedOk = try {
                convertToM4a(context, raw, converted) { percent -> onProgress(10 + percent * 85 / 100) }
                converted.length() > 0
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "Conversion failed for $id, saving the original stream")
                false
            }
            onProgress(95)

            val baseName = displayName.removeSuffix(".m4a")
            when {
                convertedOk -> writeToMusic(context, converted, displayName, MimeTypes.AUDIO_MP4, song)
                isMp4 -> writeToMusic(context, raw, displayName, MimeTypes.AUDIO_MP4, song)
                else -> writeToMusic(context, raw, "$baseName.webm", MimeTypes.AUDIO_WEBM, song)
            }
            return ExportStatus.SAVED
        } finally {
            raw.delete()
            converted.delete()
        }
    }

    /** Copies the whole cached stream to [target]. False when the song is not fully in the cache. */
    private suspend fun copyFromCache(
        cache: Cache,
        key: String,
        formatLength: Long?,
        target: File,
        onProgress: (Float) -> Unit,
    ): Boolean {
        val metadataLength = ContentMetadata.getContentLength(cache.getContentMetadata(key))
        val length = when {
            metadataLength > 0 -> metadataLength
            formatLength != null && formatLength > 0 -> formatLength
            else -> cache.getCachedLength(key, 0, C.LENGTH_UNSET.toLong()).takeIf { it > 0 } ?: return false
        }
        if (!cache.isCached(key, 0, length)) return false

        // No upstream: reading anything that is not in the cache fails instead of going online.
        val dataSource = CacheDataSource(cache, null)
        val spec = DataSpec.Builder()
            .setUri("blazify://song/$key".toUri())
            .setKey(key)
            .setPosition(0)
            .setLength(length)
            .build()
        try {
            dataSource.open(spec)
            target.outputStream().buffered().use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = dataSource.read(buffer, 0, buffer.size)
                    if (read == C.RESULT_END_OF_INPUT) break
                    out.write(buffer, 0, read)
                    total += read
                    onProgress((total.toFloat() / length).coerceIn(0f, 1f))
                }
            }
        } finally {
            dataSource.close()
        }
        return target.length() > 0
    }

    /** Writes [input] to [output] as AAC in an MP4 container. Transformer must run on a Looper thread. */
    private suspend fun convertToM4a(context: Context, input: File, output: File, onProgress: (Int) -> Unit) {
        output.delete()
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val handler = Handler(Looper.getMainLooper())
                val progressHolder = ProgressHolder()
                var transformer: Transformer? = null
                val poll = object : Runnable {
                    override fun run() {
                        val current = transformer ?: return
                        if (current.getProgress(progressHolder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                            onProgress(progressHolder.progress.coerceIn(0, 100))
                        }
                        handler.postDelayed(this, 300)
                    }
                }
                transformer = Transformer.Builder(context)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .addListener(
                        object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                handler.removeCallbacks(poll)
                                if (continuation.isActive) continuation.resume(Unit)
                            }

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException,
                            ) {
                                handler.removeCallbacks(poll)
                                if (continuation.isActive) continuation.resumeWithException(exportException)
                            }
                        },
                    )
                    .build()
                val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(input)))
                    .setRemoveVideo(true)
                    .build()
                transformer?.start(item, output.absolutePath)
                handler.post(poll)
                continuation.invokeOnCancellation {
                    handler.post {
                        handler.removeCallbacks(poll)
                        transformer?.cancel()
                    }
                }
            }
        }
    }

    private fun writeToMusic(context: Context, source: File, displayName: String, mimeType: String, song: Song) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = context.contentResolver
            val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
                put(MediaStore.Audio.Media.MIME_TYPE, mimeType)
                put(MediaStore.Audio.Media.RELATIVE_PATH, FOLDER)
                put(MediaStore.Audio.Media.TITLE, song.song.title)
                put(MediaStore.Audio.Media.ARTIST, artistNames(song))
                song.song.albumName?.let { put(MediaStore.Audio.Media.ALBUM, it) }
                put(MediaStore.Audio.Media.IS_MUSIC, 1)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val uri = resolver.insert(collection, values) ?: throw IOException("MediaStore insert failed")
            try {
                val out = resolver.openOutputStream(uri) ?: throw IOException("Could not open $uri")
                out.use { stream -> source.inputStream().use { it.copyTo(stream) } }
                resolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) },
                    null,
                    null,
                )
            } catch (e: Exception) {
                runCatching { resolver.delete(uri, null, null) }
                throw e
            }
        } else {
            val target = File(legacyFolder(), displayName)
            source.copyTo(target, overwrite = true)
            MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mimeType), null)
        }
    }

    /** Names of the files already in Music/Blazify, to show which songs were saved before. */
    fun savedFileNames(context: Context): Set<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return runCatching { legacyFolder().list()?.toSet() }.getOrNull() ?: emptySet()
        }
        return runCatching {
            val names = mutableSetOf<String>()
            context.contentResolver.query(
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                arrayOf(MediaStore.Audio.Media.DISPLAY_NAME),
                "${MediaStore.Audio.Media.RELATIVE_PATH}=?",
                arrayOf("$FOLDER/"),
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) cursor.getString(0)?.let(names::add)
            }
            names.toSet()
        }.getOrDefault(emptySet())
    }

    private fun alreadySaved(context: Context, displayName: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return runCatching { File(legacyFolder(), displayName).exists() }.getOrDefault(false)
        }
        return runCatching {
            context.contentResolver.query(
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                arrayOf(MediaStore.Audio.Media._ID),
                "${MediaStore.Audio.Media.DISPLAY_NAME}=? AND ${MediaStore.Audio.Media.RELATIVE_PATH}=?",
                arrayOf(displayName, "$FOLDER/"),
                null,
            )?.use { it.count > 0 } ?: false
        }.getOrDefault(false)
    }

    @Suppress("DEPRECATION")
    private fun legacyFolder(): File {
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Blazify")
        if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create $dir")
        return dir
    }

    private fun hasPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    fun artistNames(song: Song): String = song.artists.joinToString(", ") { it.name }

    /** The file a song is saved as: "Artist - Title.m4a". */
    fun fileName(song: Song): String {
        val artists = artistNames(song)
        val raw = if (artists.isBlank()) song.song.title else "$artists - ${song.song.title}"
        val cleaned = raw
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd('.')
        return cleaned.take(120).ifBlank { song.id } + ".m4a"
    }

    private fun toast(context: Context, message: String) {
        Handler(Looper.getMainLooper()).post { Toast.makeText(context, message, Toast.LENGTH_LONG).show() }
    }
}

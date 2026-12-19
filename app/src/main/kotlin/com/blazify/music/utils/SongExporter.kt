/**
 * Blazify Project (C) 2026
 * Licensed under GPL-3.0 | See NOTICE for contributors
 */

package com.blazify.music.utils

import android.Manifest
import android.content.ContentValues
import android.content.Context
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
import androidx.media3.exoplayer.offline.Download
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import com.blazify.music.R
import com.blazify.music.db.MusicDatabase
import com.blazify.music.db.entities.Song
import com.blazify.music.playback.DownloadUtil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Copies downloaded songs out of the app's private download cache into the shared
 * Music/Blazify folder, as ordinary .m4a files other apps can open.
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

    // Outlives the menu or screen that started it, so leaving the screen does not stop a save.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // One song at a time: re-encoding is heavy and saves started together would compete.
    private val mutex = Mutex()

    private sealed interface Outcome {
        data object Saved : Outcome
        data object AlreadySaved : Outcome
        data object NotDownloaded : Outcome
    }

    fun exportSong(context: Context, downloadUtil: DownloadUtil, song: Song) {
        val appContext = context.applicationContext
        if (!hasPermission(appContext)) {
            toast(appContext, appContext.getString(R.string.export_needs_permission))
            return
        }
        toast(appContext, appContext.getString(R.string.export_song_started, song.song.title))
        scope.launch {
            val outcome = mutex.withLock {
                runCatching { exportOne(appContext, downloadUtil, song) }
                    .onFailure { Timber.tag(TAG).e(it, "Export failed for ${song.id}") }
                    .getOrNull()
            }
            val message = when (outcome) {
                Outcome.Saved, Outcome.AlreadySaved -> appContext.getString(R.string.export_song_done)
                Outcome.NotDownloaded -> appContext.getString(R.string.export_song_not_downloaded)
                null -> appContext.getString(R.string.export_song_failed)
            }
            withContext(Dispatchers.Main) { toast(appContext, message) }
        }
    }

    fun exportAllDownloaded(context: Context, downloadUtil: DownloadUtil, database: MusicDatabase) {
        val appContext = context.applicationContext
        if (!hasPermission(appContext)) {
            toast(appContext, appContext.getString(R.string.export_needs_permission))
            return
        }
        scope.launch {
            val ids = buildList {
                downloadUtil.downloadManager.downloadIndex
                    .getDownloads(Download.STATE_COMPLETED)
                    .use { cursor -> while (cursor.moveToNext()) add(cursor.download.request.id) }
            }
            if (ids.isEmpty()) {
                withContext(Dispatchers.Main) { toast(appContext, appContext.getString(R.string.export_none)) }
                return@launch
            }
            withContext(Dispatchers.Main) {
                toast(appContext, appContext.getString(R.string.export_all_started, ids.size))
            }
            var saved = 0
            var failed = 0
            mutex.withLock {
                for (id in ids) {
                    val song = runCatching { database.song(id).first() }.getOrNull()
                    if (song == null) {
                        failed++
                        continue
                    }
                    val outcome = runCatching { exportOne(appContext, downloadUtil, song) }
                        .onFailure { Timber.tag(TAG).e(it, "Export failed for $id") }
                        .getOrNull()
                    when (outcome) {
                        Outcome.Saved, Outcome.AlreadySaved -> saved++
                        else -> failed++
                    }
                }
            }
            withContext(Dispatchers.Main) {
                toast(appContext, appContext.getString(R.string.export_all_done, saved, failed))
            }
        }
    }

    private suspend fun exportOne(context: Context, downloadUtil: DownloadUtil, song: Song): Outcome {
        val id = song.id
        val baseName = fileBaseName(song)
        if (alreadySaved(context, "$baseName.m4a")) return Outcome.AlreadySaved

        val format = runCatching { downloadUtil.database.format(id).first() }.getOrNull()
        val isMp4 = format?.mimeType?.contains("mp4", ignoreCase = true) == true
        val sourceExtension = if (isMp4) "m4a" else "webm"

        val workDir = File(context.cacheDir, "song_export").apply { mkdirs() }
        val raw = File(workDir, "$id.$sourceExtension")
        val converted = File(workDir, "$id.out.m4a")
        try {
            if (!copyFromCache(downloadUtil.downloadCache, id, format?.contentLength, raw)) {
                return Outcome.NotDownloaded
            }
            val convertedOk = runCatching { convertToM4a(context, raw, converted) }
                .onFailure { Timber.tag(TAG).w(it, "Conversion failed for $id, saving the original stream") }
                .isSuccess && converted.length() > 0

            when {
                convertedOk -> writeToMusic(context, converted, "$baseName.m4a", MimeTypes.AUDIO_MP4, song)
                isMp4 -> writeToMusic(context, raw, "$baseName.m4a", MimeTypes.AUDIO_MP4, song)
                else -> writeToMusic(context, raw, "$baseName.webm", MimeTypes.AUDIO_WEBM, song)
            }
            return Outcome.Saved
        } finally {
            raw.delete()
            converted.delete()
        }
    }

    /** Copies the whole cached stream to [target]. False when the song is not fully in the cache. */
    private fun copyFromCache(cache: Cache, key: String, formatLength: Long?, target: File): Boolean {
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
                while (true) {
                    val read = dataSource.read(buffer, 0, buffer.size)
                    if (read == C.RESULT_END_OF_INPUT) break
                    out.write(buffer, 0, read)
                }
            }
        } finally {
            dataSource.close()
        }
        return target.length() > 0
    }

    /** Writes [input] to [output] as AAC in an MP4 container. Transformer must run on a Looper thread. */
    private suspend fun convertToM4a(context: Context, input: File, output: File) {
        output.delete()
        withContext(Dispatchers.Main) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val transformer = Transformer.Builder(context)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .addListener(
                        object : Transformer.Listener {
                            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                                if (continuation.isActive) continuation.resume(Unit)
                            }

                            override fun onError(
                                composition: Composition,
                                exportResult: ExportResult,
                                exportException: ExportException,
                            ) {
                                if (continuation.isActive) continuation.resumeWithException(exportException)
                            }
                        },
                    )
                    .build()
                val item = EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(input)))
                    .setRemoveVideo(true)
                    .build()
                transformer.start(item, output.absolutePath)
                continuation.invokeOnCancellation {
                    Handler(Looper.getMainLooper()).post { transformer.cancel() }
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
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Blazify")
            if (!dir.exists() && !dir.mkdirs()) throw IOException("Could not create $dir")
            val target = File(dir, displayName)
            source.copyTo(target, overwrite = true)
            MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mimeType), null)
        }
    }

    private fun alreadySaved(context: Context, displayName: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "Blazify")
            return File(dir, displayName).exists()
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

    private fun hasPermission(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
            PackageManager.PERMISSION_GRANTED

    private fun artistNames(song: Song): String = song.artists.joinToString(", ") { it.name }

    private fun fileBaseName(song: Song): String {
        val artists = artistNames(song)
        val raw = if (artists.isBlank()) song.song.title else "$artists - ${song.song.title}"
        val cleaned = raw
            .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trimEnd('.')
        return cleaned.take(120).ifBlank { song.id }
    }

    private fun toast(context: Context, message: String) {
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
    }
}

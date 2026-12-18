// DeviceAudioSaver.kt

package com.mochyy.mochymusic.playback

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.core.net.toUri
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import coil3.imageLoader
import coil3.request.ImageRequest
import coil3.request.allowHardware
import coil3.toBitmap
import com.mochyy.mochymusic.R
import com.mochyy.mochymusic.constants.AudioQuality
import com.mochyy.mochymusic.constants.DeviceSaveFolder
import com.mochyy.mochymusic.constants.DeviceSaveFolderKey
import com.mochyy.mochymusic.constants.DownloadQuality
import com.mochyy.mochymusic.constants.DownloadQualityKey
import com.mochyy.mochymusic.constants.IpVersionKey
import com.mochyy.mochymusic.db.MusicDatabase
import com.mochyy.mochymusic.db.entities.Song
import com.mochyy.mochymusic.di.DownloadCache
import com.mochyy.mochymusic.models.MediaMetadata
import com.mochyy.mochymusic.module.TrackQuery
import com.mochyy.mochymusic.modules.SourceModules
import com.mochyy.mochymusic.ui.utils.resize
import com.mochyy.mochymusic.utils.DocumentTree
import com.mochyy.mochymusic.utils.YTPlayerUtils
import com.mochyy.mochymusic.utils.dataStore
import com.mochyy.mochymusic.utils.enumPreference
import com.mochyy.mochymusic.utils.followAppProxy
import com.music.innertube.models.IpVersion
import com.music.innertube.models.SongItem
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class DeviceSaveTrack(
    val id: String,
    val title: String,
    val artists: String,
    val album: String? = null,
    val durationSeconds: Int = 0,
    val thumbnailUrl: String? = null,
    val year: Int? = null,
    val isLocal: Boolean = false,
) {
    companion object {
        fun fromSong(song: Song): DeviceSaveTrack = DeviceSaveTrack(
            id = song.id,
            title = song.song.title,
            artists = song.artists.joinToString(", ") { it.name },
            album = song.album?.title ?: song.song.albumName,
            durationSeconds = song.song.duration,
            thumbnailUrl = song.song.thumbnailUrl,
            year = song.song.year,
            isLocal = song.song.isLocal,
        )

        fun fromSongItem(item: SongItem): DeviceSaveTrack = DeviceSaveTrack(
            id = item.id,
            title = item.title,
            artists = item.artists.joinToString(", ") { it.name },
            album = item.album?.name,
            durationSeconds = item.duration ?: 0,
            thumbnailUrl = item.thumbnail,
            year = null,
            isLocal = false,
        )

        fun fromMediaMetadata(metadata: MediaMetadata): DeviceSaveTrack = DeviceSaveTrack(
            id = metadata.id,
            title = metadata.title,
            artists = metadata.artists.joinToString(", ") { it.name },
            album = metadata.album?.title,
            durationSeconds = metadata.duration,
            thumbnailUrl = metadata.thumbnailUrl,
            year = null,
            isLocal = metadata.localUri != null,
        )
    }
}

sealed interface DeviceSaveState {
    data object Idle : DeviceSaveState
    data class Saving(val progress: Float = 0f) : DeviceSaveState
    data class Saved(val displayName: String, val folderPath: String, val uri: Uri?) : DeviceSaveState
    data class Failed(val message: String) : DeviceSaveState
}

/**
 * Saves tracks directly into the phone's public audio storage (default `Music/Melo`) via
 * Android `MediaStore` so they appear immediately in the device File Manager and Audio files.
 *
 * Reuses already-cached spans from [downloadCache] when available, transcodes WebM/Opus streams
 * to standard `.m4a` (AAC) via Media3 Transformer for universal compatibility, and embeds
 * Title, Artist, Album, Year, and Cover Art directly into the `.m4a` container.
 */
@Singleton
class DeviceAudioSaver @Inject constructor(
    @ApplicationContext private val context: Context,
    private val database: MusicDatabase,
    @DownloadCache private val downloadCache: SimpleCache,
    private val sourceModules: SourceModules,
) {
    private val connectivityManager = context.getSystemService<ConnectivityManager>()!!
    private val downloadQuality by enumPreference(context, DownloadQualityKey, DownloadQuality.HIGH)
    private val ipVersion by enumPreference(context, IpVersionKey, IpVersion.AUTO)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val activeIds = ConcurrentHashMap.newKeySet<String>()
    private val _states = MutableStateFlow<Map<String, DeviceSaveState>>(emptyMap())
    val states: StateFlow<Map<String, DeviceSaveState>> = _states.asStateFlow()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val addresses = Dns.SYSTEM.lookup(hostname)
                    return when (ipVersion) {
                        IpVersion.IPV4 -> addresses.filter { it is Inet4Address }.ifEmpty { addresses }
                        IpVersion.IPV6 -> addresses.filter { it is Inet6Address }.ifEmpty { addresses }
                        IpVersion.AUTO -> addresses
                    }
                }
            })
            .followAppProxy()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(45, TimeUnit.SECONDS)
            .build()
    }

    fun stateOf(songId: String): Flow<DeviceSaveState> =
        states.map { it[songId] ?: DeviceSaveState.Idle }.distinctUntilChanged()

    fun saveSongById(songId: String, isAutoSave: Boolean = false) {
        scope.launch {
            val song = database.song(songId).first() ?: return@launch
            save(DeviceSaveTrack.fromSong(song), isAutoSave = isAutoSave)
        }
    }

    fun save(track: DeviceSaveTrack, isAutoSave: Boolean = false) {
        if (track.isLocal) {
            if (!isAutoSave) showToast(context.getString(R.string.save_to_device_already_local))
            return
        }
        if (!activeIds.add(track.id)) return

        scope.launch {
            val folder = readPreferredFolder()
            val notifId = NOTIF_BASE_ID + (track.id.hashCode() and 0x7FFF)
            try {
                updateState(track.id, DeviceSaveState.Saving(0f))
                if (!isAutoSave) {
                    showToast(context.getString(R.string.save_to_device_starting, folder.displayPath))
                }
                showProgressNotification(notifId, track.title, 0, indeterminate = true)

                val saved = saveInternal(track, folder, isAutoSave) { progress ->
                    updateState(track.id, DeviceSaveState.Saving(progress))
                    showProgressNotification(notifId, track.title, (progress * 100).toInt().coerceIn(0, 100), indeterminate = false)
                }

                if (saved != null) {
                    updateState(track.id, saved)
                    showCompletedNotification(notifId, track.title, saved.folderPath, saved.uri, mimeTypeForExt(saved.displayName.substringAfterLast('.', "m4a")))
                    if (!isAutoSave) {
                        showToast(context.getString(R.string.save_to_device_done, saved.folderPath))
                    }
                } else {
                    // Auto-save skipped because file already existed
                    updateState(track.id, DeviceSaveState.Idle)
                    cancelNotification(notifId)
                }
            } catch (e: Exception) {
                Log.e(LOG_TAG, "Failed saving ${track.id} to device storage", e)
                val reason = e.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.save_to_device_failed)
                updateState(track.id, DeviceSaveState.Failed(reason))
                showFailedNotification(notifId, track.title)
                if (!isAutoSave) {
                    showToast(context.getString(R.string.save_to_device_failed))
                }
            } finally {
                activeIds.remove(track.id)
            }
        }
    }

    private suspend fun saveInternal(
        track: DeviceSaveTrack,
        folder: DeviceSaveFolder,
        isAutoSave: Boolean,
        onProgress: (Float) -> Unit,
    ): DeviceSaveState.Saved? {
        val workDir = File(context.cacheDir, "device_save").apply { mkdirs() }
        val token = "${track.id}_${System.currentTimeMillis()}"
        val rawFile = File(workDir, "$token.raw")
        val convertedFile = File(workDir, "$token.converted.m4a")
        val opusFallbackFile = File(workDir, "$token.fallback.opus")
        val taggedFile = File(workDir, "$token.tagged.m4a")

        try {
            // 1. Obtain audio bytes: prefer already-cached spans to avoid re-downloading
            val cachedSpans = cachedSpansOf(track.id)
            if (cachedSpans != null) {
                rawFile.outputStream().buffered(256 * 1024).use { out ->
                    cachedSpans.forEach { span ->
                        span.inputStream().use { it.copyTo(out, 256 * 1024) }
                    }
                }
                onProgress(0.60f)
            } else {
                downloadAudioToFile(track, rawFile) { fraction ->
                    onProgress(fraction * 0.65f)
                }
            }

            if (!rawFile.exists() || rawFile.length() == 0L) {
                throw IOException("Downloaded audio stream is empty")
            }

            // 2. Inspect actual container format
            val detectedExt = detectExtension(rawFile)
            var finalFile = rawFile
            var finalExt = detectedExt

            // 3. Convert WebM/Opus to universal .m4a (AAC) so Android Audio Files & all players see it natively
            if (detectedExt == "webm") {
                onProgress(0.72f)
                val transcoded = transcodeWebmToM4a(rawFile, convertedFile)
                if (transcoded && convertedFile.exists() && convertedFile.length() > 0L) {
                    finalFile = convertedFile
                    finalExt = "m4a"
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && OggOpusRemux.remux(listOf(rawFile), opusFallbackFile)) {
                    finalFile = opusFallbackFile
                    finalExt = "opus"
                }
            }

            onProgress(0.85f)

            // 4. Embed Title, Artist, Album, Year, and Cover Art directly into .m4a container
            if (finalExt == "m4a") {
                val coverJpeg = fetchCoverJpeg(track.thumbnailUrl)
                val tags = Mp4MetadataTagger.Tags(
                    title = track.title,
                    artist = track.artists,
                    album = track.album,
                    year = track.year,
                    coverJpeg = coverJpeg,
                )
                if (Mp4MetadataTagger.tag(finalFile, taggedFile, tags)) {
                    finalFile = taggedFile
                }
            }

            onProgress(0.92f)

            // 5. Write into public device storage via MediaStore so it appears in Device Audio Files
            val baseName = buildBaseName(track)
            val mimeType = mimeTypeForExt(finalExt)
            val result = writeToPublicStorage(
                sourceFile = finalFile,
                baseName = baseName,
                extension = finalExt,
                mimeType = mimeType,
                track = track,
                folder = folder,
                skipIfExists = isAutoSave,
            )
            onProgress(1f)
            return result
        } finally {
            rawFile.delete()
            convertedFile.delete()
            opusFallbackFile.delete()
            taggedFile.delete()
        }
    }

    private suspend fun downloadAudioToFile(
        track: DeviceSaveTrack,
        dest: File,
        onProgress: (Float) -> Unit,
    ) {
        val query = TrackQuery(
            title = track.title,
            artists = track.artists.split(",").map { it.trim() }.filter { it.isNotEmpty() },
            album = track.album,
            durationMs = track.durationSeconds.takeIf { it > 0 }?.times(1000L),
        )
        val moduleRoute = runCatching {
            sourceModules.downloadRoute(query, emptySet())
        }.getOrNull() as? SourceModules.Route.Module

        val (streamUrl, headers, expectedLength) = if (moduleRoute != null) {
            Triple(moduleRoute.stream.url, moduleRoute.stream.headers, -1L)
        } else {
            val ytQuality = when (downloadQuality) {
                DownloadQuality.HIGH -> AudioQuality.HIGH
                DownloadQuality.MEDIUM -> AudioQuality.MEDIUM
                DownloadQuality.LOW -> AudioQuality.LOW
            }
            val playbackData = YTPlayerUtils.playerResponseForPlayback(
                videoId = track.id,
                audioQuality = ytQuality,
                connectivityManager = connectivityManager,
            ).getOrThrow()
            val length = playbackData.format.contentLength ?: -1L
            val url = if (length > 0L) {
                "${playbackData.streamUrl}&range=0-$length"
            } else {
                playbackData.streamUrl
            }
            Triple(url, playbackData.streamHeaders, length)
        }

        val requestBuilder = Request.Builder().url(streamUrl)
        headers.forEach { (k, v) -> requestBuilder.header(k, v) }

        httpClient.newCall(requestBuilder.build()).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} while downloading audio")
            }
            val body = response.body ?: throw IOException("Empty response body")
            val total = body.contentLength().takeIf { it > 0L } ?: expectedLength
            body.byteStream().use { input ->
                dest.outputStream().buffered(256 * 1024).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    var lastReported = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        copied += read
                        if (total > 0L && copied - lastReported >= 128 * 1024) {
                            lastReported = copied
                            onProgress((copied.toFloat() / total.toFloat()).coerceIn(0f, 1f))
                        }
                    }
                }
            }
        }
        onProgress(1f)
    }

    @OptIn(UnstableApi::class)
    private suspend fun transcodeWebmToM4a(inputFile: File, outputFile: File): Boolean =
        runCatching {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<Unit> { continuation ->
                    val listener = object : Transformer.Listener {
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
                    }

                    val transformer = Transformer.Builder(context)
                        .setAudioMimeType(MimeTypes.AUDIO_AAC)
                        .addListener(listener)
                        .build()

                    val editedItem = EditedMediaItem.Builder(MediaItem.fromUri(inputFile.toUri()))
                        .setRemoveVideo(true)
                        .build()

                    transformer.start(editedItem, outputFile.absolutePath)

                    continuation.invokeOnCancellation {
                        mainHandler.post { transformer.cancel() }
                        outputFile.delete()
                    }
                }
            }
            true
        }.getOrElse { e ->
            Log.w(LOG_TAG, "WebM to M4A transcode failed, falling back to Opus remux", e)
            outputFile.delete()
            false
        }

    private fun writeToPublicStorage(
        sourceFile: File,
        baseName: String,
        extension: String,
        mimeType: String,
        track: DeviceSaveTrack,
        folder: DeviceSaveFolder,
        skipIfExists: Boolean,
    ): DeviceSaveState.Saved? {
        val fileName = "$baseName.$extension"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            writeWithMediaStoreQ(sourceFile, baseName, extension, fileName, mimeType, track, folder, skipIfExists)
        } else {
            writeLegacyExternalStorage(sourceFile, baseName, extension, mimeType, folder, skipIfExists)
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun writeWithMediaStoreQ(
        sourceFile: File,
        baseName: String,
        extension: String,
        initialFileName: String,
        mimeType: String,
        track: DeviceSaveTrack,
        folder: DeviceSaveFolder,
        skipIfExists: Boolean,
    ): DeviceSaveState.Saved? {
        val resolver = context.contentResolver
        val (collectionUri, relativePath, isAudioCollection) = when (folder) {
            DeviceSaveFolder.MUSIC -> Triple(
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                "${Environment.DIRECTORY_MUSIC}/$MELO_SUBFOLDER/",
                true,
            )
            DeviceSaveFolder.DOWNLOADS -> Triple(
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                "${Environment.DIRECTORY_DOWNLOADS}/$MELO_SUBFOLDER/",
                false,
            )
        }

        // Check if this song already exists in the destination folder
        val existingUri = findExistingMediaStoreItem(collectionUri, relativePath, initialFileName)
        if (existingUri != null) {
            if (skipIfExists) return null
            // Attempt to overwrite our own previous export cleanly instead of creating duplicates
            val overwritten = runCatching {
                resolver.openOutputStream(existingUri, "wt")?.use { out ->
                    sourceFile.inputStream().use { it.copyTo(out, 256 * 1024) }
                } ?: return@runCatching false
                true
            }.getOrDefault(false)
            if (overwritten) {
                return DeviceSaveState.Saved(initialFileName, folder.displayPath, existingUri)
            }
        }

        val finalFileName = if (existingUri != null) {
            findUniqueMediaStoreName(collectionUri, relativePath, baseName, extension)
        } else {
            initialFileName
        }

        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, finalFileName)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (isAudioCollection) {
                put(MediaStore.Audio.Media.IS_MUSIC, 1)
                put(MediaStore.Audio.Media.TITLE, track.title)
                if (track.artists.isNotBlank()) put(MediaStore.Audio.Media.ARTIST, track.artists)
                if (!track.album.isNullOrBlank()) put(MediaStore.Audio.Media.ALBUM, track.album)
                if (track.durationSeconds > 0) put(MediaStore.Audio.Media.DURATION, track.durationSeconds * 1000L)
                if (track.year != null && track.year > 0) put(MediaStore.Audio.Media.YEAR, track.year)
            }
        }

        val insertedUri = resolver.insert(collectionUri, values)
            ?: throw IOException("Could not create MediaStore entry in ${folder.displayPath}")

        try {
            resolver.openOutputStream(insertedUri)?.use { out ->
                sourceFile.inputStream().use { it.copyTo(out, 256 * 1024) }
            } ?: throw IOException("Could not open output stream for $finalFileName")

            val publishValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(insertedUri, publishValues, null, null)
            return DeviceSaveState.Saved(finalFileName, folder.displayPath, insertedUri)
        } catch (e: Exception) {
            runCatching { resolver.delete(insertedUri, null, null) }
            throw e
        }
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun findExistingMediaStoreItem(collectionUri: Uri, relativePath: String, displayName: String): Uri? {
        val projection = arrayOf(MediaStore.MediaColumns._ID)
        val selection = "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} = ?"
        val args = arrayOf(displayName, relativePath)
        return runCatching {
            context.contentResolver.query(collectionUri, projection, selection, args, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val id = cursor.getLong(0)
                    ContentUris.withAppendedId(collectionUri, id)
                } else null
            }
        }.getOrNull()
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun findUniqueMediaStoreName(
        collectionUri: Uri,
        relativePath: String,
        baseName: String,
        extension: String,
    ): String {
        var n = 2
        while (n < 100) {
            val candidate = "$baseName ($n).$extension"
            if (findExistingMediaStoreItem(collectionUri, relativePath, candidate) == null) {
                return candidate
            }
            n++
        }
        return "${baseName}_${System.currentTimeMillis()}.$extension"
    }

    @Suppress("DEPRECATION")
    private fun writeLegacyExternalStorage(
        sourceFile: File,
        baseName: String,
        extension: String,
        mimeType: String,
        folder: DeviceSaveFolder,
        skipIfExists: Boolean,
    ): DeviceSaveState.Saved? {
        val publicRoot = when (folder) {
            DeviceSaveFolder.MUSIC -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
            DeviceSaveFolder.DOWNLOADS -> Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        }
        val targetDir = File(publicRoot, MELO_SUBFOLDER).apply { mkdirs() }
        if (!targetDir.exists() || !targetDir.canWrite()) {
            throw IOException("Storage permission required to write to ${folder.displayPath}")
        }

        val targetFile = File(targetDir, "$baseName.$extension")
        if (targetFile.exists() && skipIfExists) return null

        sourceFile.inputStream().use { input ->
            targetFile.outputStream().buffered(256 * 1024).use { output ->
                input.copyTo(output, 256 * 1024)
            }
        }
        MediaScannerConnection.scanFile(
            context,
            arrayOf(targetFile.absolutePath),
            arrayOf(mimeType),
            null,
        )
        return DeviceSaveState.Saved(targetFile.name, folder.displayPath, targetFile.toUri())
    }

    private fun cachedSpansOf(mediaId: String): List<File>? {
        val length = ContentMetadata.getContentLength(downloadCache.getContentMetadata(mediaId))
        val spans = downloadCache.getCachedSpans(mediaId).filter { it.isCached }.sortedBy { it.position }
        var expected = 0L
        for (span in spans) {
            if (span.position != expected) return null
            expected += span.length
        }
        if (spans.isEmpty() || (length > 0 && expected != length)) return null
        val files = spans.mapNotNull { it.file }
        return if (files.size == spans.size) files else null
    }

    private fun detectExtension(file: File): String {
        val head = ByteArray(64)
        val read = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
        if (read < 4) return "m4a"
        fun at(offset: Int, text: String) = text.indices.all { head[offset + it] == text[it].code.toByte() }
        return when {
            at(0, "fLaC") -> "flac"
            at(0, "OggS") -> if (read >= 36 && (28..read - 8).any { at(it, "OpusHead") }) "opus" else "ogg"
            at(0, "ID3") || (head[0] == 0xFF.toByte() && (head[1].toInt() and 0xE0) == 0xE0) -> "mp3"
            at(0, "RIFF") -> "wav"
            head[0] == 0x1A.toByte() && head[1] == 0x45.toByte() && head[2] == 0xDF.toByte() && head[3] == 0xA3.toByte() -> "webm"
            read >= 8 && at(4, "ftyp") -> "m4a"
            else -> "m4a"
        }
    }

    private fun mimeTypeForExt(ext: String): String = when (ext.lowercase()) {
        "m4a", "mp4" -> "audio/mp4"
        "mp3" -> "audio/mpeg"
        "flac" -> "audio/flac"
        "opus", "ogg" -> "audio/ogg"
        "wav" -> "audio/wav"
        "webm" -> "audio/webm"
        else -> "audio/mp4"
    }

    private fun buildBaseName(track: DeviceSaveTrack): String {
        val raw = if (track.artists.isBlank()) track.title else "${track.artists} - ${track.title}"
        return DocumentTree.safeName(raw, track.id)
    }

    private suspend fun fetchCoverJpeg(url: String?): ByteArray? {
        if (url.isNullOrBlank()) return null
        val request = ImageRequest.Builder(context)
            .data(url.resize(COVER_SIZE_PX, COVER_SIZE_PX))
            .allowHardware(false)
            .build()
        val bitmap = runCatching { context.imageLoader.execute(request).image?.toBitmap() }.getOrNull() ?: return null
        return runCatching {
            ByteArrayOutputStream().use { out ->
                if (bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)) out.toByteArray() else null
            }
        }.getOrNull()
    }

    private suspend fun readPreferredFolder(): DeviceSaveFolder {
        val raw = runCatching { context.dataStore.data.first()[DeviceSaveFolderKey] }.getOrNull()
        return DeviceSaveFolder.entries.firstOrNull { it.name == raw } ?: DeviceSaveFolder.MUSIC
    }

    private fun updateState(songId: String, state: DeviceSaveState) {
        _states.update { current -> current + (songId to state) }
    }

    private fun showToast(message: String) {
        mainHandler.post {
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService<NotificationManager>() ?: return
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.save_to_device_channel_name),
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = context.getString(R.string.save_to_device_channel_desc)
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    private fun canPostNotifications(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun showProgressNotification(notifId: Int, title: String, progress: Int, indeterminate: Boolean) {
        if (!canPostNotifications()) return
        ensureNotificationChannel()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.save_to_device)
            .setContentTitle(title)
            .setContentText(context.getString(R.string.save_to_device_notif_saving))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, indeterminate)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(notifId, notification) }
    }

    private fun showCompletedNotification(notifId: Int, title: String, folderPath: String, uri: Uri?, mimeType: String) {
        if (!canPostNotifications()) return
        ensureNotificationChannel()
        val openPendingIntent = uri?.let { fileUri ->
            val viewIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(fileUri, mimeType)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            PendingIntent.getActivity(
                context,
                notifId,
                viewIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.save_to_device)
            .setContentTitle(title)
            .setContentText(context.getString(R.string.save_to_device_notif_done, folderPath))
            .setAutoCancel(true)
            .apply { if (openPendingIntent != null) setContentIntent(openPendingIntent) }
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(notifId, notification) }
    }

    private fun showFailedNotification(notifId: Int, title: String) {
        if (!canPostNotifications()) return
        ensureNotificationChannel()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.error)
            .setContentTitle(title)
            .setContentText(context.getString(R.string.save_to_device_failed))
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(notifId, notification) }
    }

    private fun cancelNotification(notifId: Int) {
        runCatching { NotificationManagerCompat.from(context).cancel(notifId) }
    }

    private companion object {
        const val LOG_TAG = "DeviceAudioSaver"
        const val CHANNEL_ID = "device_audio_save"
        const val MELO_SUBFOLDER = "Melo"
        const val COVER_SIZE_PX = 600
        const val NOTIF_BASE_ID = 42000
    }
}

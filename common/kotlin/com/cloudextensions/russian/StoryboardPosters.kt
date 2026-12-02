package com.cloudextensions.russian

import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import com.lagradost.cloudstream3.app
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Request
import kotlin.coroutines.resume

internal object StoryboardPosters {
    private const val MAX_SHEET_BYTES = 524_288L
    private const val MAX_CACHED_POSTERS = 192
    private const val VISIBLE_FRAMES = 3
    private val coordinates = Regex("""^xywh=(\d{1,4}),(\d{1,4}),(\d{1,3}),(\d{1,3})$""")
    private val cleanup = Any()
    private val mediaSlots = Semaphore(VISIBLE_FRAMES)
    private val mediaWorkers by lazy {
        Executors.newFixedThreadPool(VISIBLE_FRAMES) { task ->
            Thread(task, "CloudExtensions-Poster").apply { isDaemon = true }
        }
    }

    data class Frame(val sheet: String, val x: Int, val y: Int, val width: Int, val height: Int)

    fun frames(text: String, base: String): List<Frame> {
        if (!text.trimStart('\uFEFF').startsWith("WEBVTT")) return emptyList()
        val sheets = text.lineSequence().mapNotNull { line ->
            val url = Metadata.imageUrl(base, line.trim().takeIf { "#xywh=" in it }) ?: return@mapNotNull null
            val (x, y, width, height) = coordinates.matchEntire(url.substringAfterLast('#'))
                ?.groupValues?.drop(1)?.map(String::toInt) ?: return@mapNotNull null
            if (width < 100 || height < 75) return@mapNotNull null
            Frame(url.substringBeforeLast('#'), x, y, width, height)
        }.distinctBy { it.sheet }.take(120).toList()
        if (sheets.size <= 6) return sheets
        return listOf(0, 1, sheets.size / 2, 2, sheets.size / 4, sheets.size * 3 / 4)
            .distinct().map(sheets::get)
    }

    fun cached(video: String): String? = destination(video)?.takeIf { it.isFile && it.length() > 0 }
        ?.posterUrl()

    private fun File.posterUrl() = toURI().toASCIIString().replaceFirst("file:/", "file:///")

    private fun destination(video: String): File? {
        val cache = ImagePrefetch.cacheDirectory() ?: return null
        val key = MessageDigest.getInstance("SHA-256").digest(videoKey(video).toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(File(cache, "cloudextensions-storyboards"), "$key.jpg")
    }

    private fun saveBitmap(destination: File, bitmap: Bitmap): String? {
        val folder = destination.parentFile ?: return null
        if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) return null
        val temp = File.createTempFile("poster-", ".tmp", folder)
        try {
            if (!temp.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 86, it) }) return null
            if (!temp.renameTo(destination)) return null
            synchronized(cleanup) {
                val posters = folder.listFiles { file -> file.extension == "jpg" && file != destination }.orEmpty()
                posters.sortedByDescending { it.lastModified() }.drop(MAX_CACHED_POSTERS - 1).forEach { it.delete() }
            }
            return destination.posterUrl()
        } finally {
            temp.delete()
        }
    }

    suspend fun fromVideo(video: String, sources: List<String>, referer: String): String? {
        val file = destination(video) ?: return null
        cached(video)?.let { return it }
        return mediaSlots.withPermit {
            cached(video)?.let { return@withPermit it }
            val input = withContext(Dispatchers.IO) { File.createTempFile("frame-", ".mp4", file.parentFile?.parentFile) }
            try {
                for (media in sources) {
                    val ready = RequestLimits.optional(1800) { Mp4PosterInput.prepare(input, media, referer) }
                    if (ready != true) continue
                    val bitmap = decodeFrame(input)
                    if (bitmap != null) {
                        return@withPermit try {
                            withContext(Dispatchers.IO) { saveBitmap(file, bitmap) }
                        } finally { bitmap.recycle() }
                    }
                }
                null
            } finally {
                input.delete()
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun decodeFrame(input: File): Bitmap? =
        suspendCancellableCoroutine { pending ->
            mediaWorkers.execute {
                if (!pending.isActive) return@execute
                val bitmap = try {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(input.path)
                        retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    } finally {
                        retriever.release()
                    }
                } catch (_: Exception) {
                    null
                } catch (_: LinkageError) {
                    null
                }
                if (pending.isActive) pending.resume(bitmap) { bitmap?.recycle() }
                else bitmap?.recycle()
            }
        }

    suspend fun save(video: String, frame: Frame, headers: Map<String, String>): String? {
        val destination = destination(video) ?: return null
        val request = Request.Builder().url(frame.sheet)
        headers.forEach { (key, value) -> request.header(key, value) }
        val bytes = Network.read(request.build(), app.baseClient) { response ->
            if (!response.isSuccessful) return@read null
            val body = response.body ?: return@read null
            val input = body.source()
            if (input.request(MAX_SHEET_BYTES + 1)) return@read null
            input.readByteArray()
        } ?: return null
        return withContext(Dispatchers.IO) {
            @Suppress("DEPRECATION")
            val decoder = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false) ?: return@withContext null
            val bitmap = try {
                val right = frame.x + frame.width
                val bottom = frame.y + frame.height
                if (right > decoder.width || bottom > decoder.height) return@withContext null
                decoder.decodeRegion(Rect(frame.x, frame.y, right, bottom), null) ?: return@withContext null
            } finally {
                decoder.recycle()
            }
            try { saveBitmap(destination, bitmap) } finally { bitmap.recycle() }
        }
    }
}

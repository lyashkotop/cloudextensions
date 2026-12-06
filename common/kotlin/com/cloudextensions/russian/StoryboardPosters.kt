package com.cloudextensions.russian

import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import android.media.MediaMetadataRetriever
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
import kotlin.math.abs

internal object StoryboardPosters {
    private const val MAX_SHEET_BYTES = 2L * 1024 * 1024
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
        var cue: Pair<Double, Double>? = null
        val frames = text.lineSequence().mapNotNull { line ->
            if (line.isBlank()) cue = null
            if (" --> " in line) {
                val start = seconds(line.substringBefore(" --> ").trim())
                val end = seconds(line.substringAfter(" --> ").trim().substringBefore(' '))
                cue = if (start != null && end != null && end > start) start to end else null
            }
            val (start, end) = cue ?: return@mapNotNull null
            val url = Metadata.imageUrl(base, line.trim().takeIf { "#xywh=" in it }) ?: return@mapNotNull null
            val (x, y, width, height) = coordinates.matchEntire(url.substringAfterLast('#'))
                ?.groupValues?.drop(1)?.map(String::toInt) ?: return@mapNotNull null
            if (width < 96 || height < 48) return@mapNotNull null
            TimedFrame(start, end, Frame(url.substringBeforeLast('#'), x, y, width, height))
        }.take(3_000).toList()
        val midpoint = (frames.maxOfOrNull { it.end } ?: return emptyList()) / 2
        return frames.sortedBy { abs((it.start + it.end) / 2 - midpoint) }
            .distinctBy { it.frame.sheet }.take(3).map { it.frame }
    }

    private data class TimedFrame(val start: Double, val end: Double, val frame: Frame)

    private fun seconds(timestamp: String): Double? {
        val parts = timestamp.split(':')
        if (parts.size !in 2..3) return null
        return parts.fold(0.0) { time, part ->
            time * 60 + (part.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 } ?: return null)
        }
    }

    fun cached(video: String): String? = destination(video)?.takeIf { it.isFile && it.length() > 0 }
        ?.posterUrl()

    fun cachedHome(video: String): String? = cached(video)
        ?: destination(video, home = true)?.takeIf { it.isFile && it.length() > 0 }?.posterUrl()

    private fun File.posterUrl() = toURI().toASCIIString().replaceFirst("file:/", "file:///")

    private fun destination(video: String, home: Boolean = false): File? {
        val cache = ImagePrefetch.cacheDirectory() ?: return null
        val prefix = if (home) "midpoint:" else "cover-policy-v2:"
        val key = MessageDigest.getInstance("SHA-256").digest((prefix + NoodleCatalogue.identity(video)).toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(File(cache, "cloudextensions-storyboards"), "$key.jpg")
    }

    fun saveCover(video: String, bitmap: Bitmap, home: Boolean = false): String? =
        destination(video, home)?.let { saveBitmap(it, bitmap) }

    suspend fun fingerprint(video: String, poster: String?): String? = withContext(Dispatchers.IO) {
        val file = destination(video)?.takeIf { it.posterUrl() == poster && it.isFile } ?: return@withContext null
        runCatching {
            val hash = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    hash.update(buffer, 0, count)
                }
            }
            hash.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()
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

    suspend fun fromVideo(video: String, sources: List<String>, referer: String, replace: Boolean): String? {
        val file = destination(video) ?: return null
        return mediaSlots.withPermit {
            if (!replace) cached(video)?.let { return@withPermit it }
            for (media in sources) {
                val bitmap = decodeFrame(media, referer) ?: continue
                return@withPermit try {
                    withContext(Dispatchers.IO) { saveBitmap(file, bitmap) }
                } finally { bitmap.recycle() }
            }
            null
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun decodeFrame(media: String, referer: String): Bitmap? =
        suspendCancellableCoroutine { pending ->
            mediaWorkers.execute {
                if (!pending.isActive) return@execute
                val bitmap = try {
                    val retriever = MediaMetadataRetriever()
                    try {
                        val headers = buildMap {
                            put("User-Agent", NoodlePlayback.USER_AGENT)
                            if (referer.isNotBlank()) put("Referer", referer)
                        }
                        retriever.setDataSource(media, headers)
                        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                            ?.toLongOrNull()?.takeIf { it in 1..(Long.MAX_VALUE / 500) }
                        durationMs?.let {
                            val midpointUs = it * 500
                            sequenceOf(MediaMetadataRetriever.OPTION_CLOSEST, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                                .firstNotNullOfOrNull { option ->
                                    if (!pending.isActive) return@firstNotNullOfOrNull null
                                    runCatching { retriever.getFrameAtTime(midpointUs, option) }
                                        .getOrNull()?.takeIf { frame ->
                                            frame.usableAsCover().also { usable -> if (!usable) frame.recycle() }
                                        }
                                }
                        }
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

    internal fun Bitmap.usableAsCover(): Boolean {
        val pixels = IntArray(8 * 8)
        for (row in 0 until 8) for (column in 0 until 8) {
            val pixel = getPixel(column * width / 8, row * height / 8)
            pixels[row * 8 + column] = ((pixel shr 16 and 255) * 3 + (pixel shr 8 and 255) * 6 + (pixel and 255)) / 10
        }
        return pixels.count { it > 20 } >= 8 && pixels.max() - pixels.min() >= 16
    }

    suspend fun save(video: String, frame: Frame, headers: Map<String, String>): String? {
        val destination = destination(video) ?: return null
        val request = Request.Builder().url(frame.sheet)
        headers.forEach { (key, value) -> request.header(key, value) }
        val bytes = Network.read(request.build(), NoodlePosters.storyboardClient) { response ->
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
            try {
                if (bitmap.usableAsCover()) saveBitmap(destination, bitmap) else null
            } finally { bitmap.recycle() }
        }
    }
}

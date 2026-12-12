package com.cloudextensions.russian

import android.graphics.BitmapFactory
import com.lagradost.cloudstream3.app
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import org.jsoup.nodes.Document

private const val VISIBLE_REQUESTS = 24
private const val BACKGROUND_REQUESTS = 8
private const val TOTAL_REQUESTS = 32
private const val PER_HOST_REQUESTS = 28
private const val LEADING_TIMEOUT_MS = 2500L
private const val ALTERNATE_TIMEOUT_MS = 2100L
private const val ALTERNATE_COUNT = 4
private const val LARGE_PREVIEW_MS = 850L
private const val DETAIL_TIMEOUT_MS = 1000L
private const val PREVIEW_MS = 650L
private const val OVERSIZE_BYTES = 1_048_577L
private const val PREVIEW_SEGMENTS = 4
private const val FILENAME_INDEX = 3
private const val SIGNATURE_BYTES = 3
private const val MIN_WIDTH = 96
private const val MIN_HEIGHT = 64
private const val SAMPLE_SIDE = 160
private const val SAMPLE_COUNT = 64
private const val GRID_SIDE = 8
private const val RED_SHIFT = 16
private const val RED_WEIGHT = 3
private const val GREEN_SHIFT = 8
private const val GREEN_WEIGHT = 6
private const val CHANNEL_MASK = 255
private const val WEIGHT_SUM = 10
private const val DARK_THRESHOLD = 20
private const val MIN_LIT_SAMPLES = 8
private const val MIN_CONTRAST = 16
private const val CACHE_MIB = 48L
private const val KIB = 1024
private const val RETAINED_FILES = 383

/** Decode site posters before handing them to the home adapter. */
internal class NoodleHomePosters(
    cacheDirectory: File?,
    private val detail: suspend (String) -> Document,
) {
    private val directory = cacheDirectory?.let { File(it, "noodle-home-jpegs") }
    private val visible = Semaphore(VISIBLE_REQUESTS)
    private val background = Semaphore(BACKGROUND_REQUESTS)
    private val writes = Any()
    private val client by lazy {
        app.baseClient
            .newBuilder()
            .dispatcher(
                Dispatcher().apply {
                    maxRequests = TOTAL_REQUESTS
                    maxRequestsPerHost = PER_HOST_REQUESTS
                }
            )
            .build()
    }

    suspend fun prepare(cards: List<VideoCard>, prefetch: Boolean = false): List<VideoCard> {
        val permits = if (prefetch) background else visible

        suspend fun prepareBatch(batch: List<VideoCard>, budget: Long): List<VideoCard> =
            coroutineScope {
                batch
                    .map { card ->
                        async {
                            if (cached(card) != null) return@async card
                            val poster =
                                RequestLimits.optional(budget) {
                                    permits.withPermit { resolve(card) }
                                }
                            if (poster == null) card else card.copy(poster = poster)
                        }
                    }
                    .awaitAll()
            }

        val preferred = prepareBatch(cards.take(LEADING_COVERS), LEADING_TIMEOUT_MS)
        if (preferred.all { cached(it) != null }) return preferred + cards.drop(LEADING_COVERS)

        // Keep the row intact. Move a replacement forward only after decoding its actual JPEG.
        val alternates =
            prepareBatch(cards.drop(LEADING_COVERS).take(ALTERNATE_COUNT), ALTERNATE_TIMEOUT_MS)
        val (ready, remaining) = (preferred + alternates).partition { cached(it) != null }
        return ready + remaining + cards.drop(preferred.size + alternates.size)
    }

    fun readyFirst(cards: List<VideoCard>): List<VideoCard> {
        val candidates = cards.take(LEADING_COVERS + ALTERNATE_COUNT)
        val (ready, remaining) = candidates.partition { cached(it) != null }
        return ready + remaining + cards.drop(candidates.size)
    }

    private fun file(card: VideoCard): File? {
        val cache = directory ?: return null
        val key =
            MessageDigest.getInstance("SHA-256")
                .digest(NoodleCatalogue.identity(card.url).toByteArray())
                .joinToString("") { "%02x".format(it) }
        return File(cache, "$key.jpg")
    }

    private fun File.posterUrl() = toURI().toASCIIString().replaceFirst("file:/", "file:///")

    fun cached(card: VideoCard) = file(card)?.takeIf { it.isFile && it.length() > 0 }?.posterUrl()

    private suspend fun resolve(card: VideoCard): String? {
        if (cached(card) != null) return card.poster
        val origin =
            card.url
                .toHttpUrlOrNull()
                ?.newBuilder()
                ?.encodedPath("/")
                ?.query(null)
                ?.fragment(null)
                ?.build()
                ?.toString() ?: card.url
        val tried = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        suspend fun image(url: String, budget: Long): String? {
            if (!tried.add(url)) return null
            return if (verify(card, url, Network.imageHeaders(url, origin), budget)) url else null
        }

        val listing = card.poster?.let { NoodleSearchPosters.directImage(it) ?: it }
        val larger = largerPreview(card)
        return coroutineScope {
            val listingImage = async {
                larger?.let { image(it, LARGE_PREVIEW_MS) }
                    ?: listing?.let { image(it, PREVIEW_MS) }
            }
            val declared = async {
                val page =
                    RequestLimits.optional(DETAIL_TIMEOUT_MS) { detail(card.url) }
                        ?: return@async null
                if (NoodleCatalogue.identity(page.baseUri()) != NoodleCatalogue.identity(card.url))
                    return@async null
                NoodleSearchPosters.publishedImages(page)
                    .flatMap { listOfNotNull(NoodleSearchPosters.directImage(it), it) }
                    .firstNotNullOfOrNull { image(it, PREVIEW_MS) }
            }
            val (ready, other) =
                select {
                    listingImage.onAwait { it to declared }
                    declared.onAwait { it to listingImage }
                }
            if (ready == null) other.await() else ready.also { other.cancel() }
        }
    }

    suspend fun verify(
        card: VideoCard,
        url: String,
        headers: Map<String, String>,
        budget: Long,
    ): Boolean =
        RequestLimits.optional(budget) {
            val request =
                Request.Builder()
                    .url(url)
                    .apply { headers.forEach { (name, value) -> header(name, value) } }
                    .build()
            val bytes =
                Network.read(request, client) { response ->
                    val body = response.body?.source() ?: return@read null
                    if (!response.isSuccessful || body.request(OVERSIZE_BYTES)) null
                    else body.readByteArray()
                } ?: return@optional false
            withContext(Dispatchers.IO) {
                if (!usableJpeg(bytes)) return@withContext false
                save(card, bytes)
                true
            }
        } == true

    fun displayUrl(card: VideoCard): String? =
        largerPreview(card) ?: card.poster?.let { NoodleSearchPosters.directImage(it) ?: it }

    private fun largerPreview(card: VideoCard): String? {
        val url = card.poster?.toHttpUrlOrNull() ?: return null
        val path = url.pathSegments
        val isPreview =
            path.size == PREVIEW_SEGMENTS &&
                path[0] == "videos" &&
                path[FILENAME_INDEX] == "preview_320.jpg"
        return when {
            url.host != "cdn2.pvvstream.pro" || !isPreview -> null
            NoodleCatalogue.identity(card.url) != "watch:${path[1]}_${path[2]}" -> null
            else ->
                url.newBuilder()
                    .setPathSegment(FILENAME_INDEX, "preview_800.jpg")
                    .build()
                    .toString()
        }
    }

    companion object {
        const val LEADING_COVERS = 3
    }

    private fun hasJpegSignature(bytes: ByteArray): Boolean {
        if (bytes.size < SIGNATURE_BYTES) return false
        return bytes[0] == 0xff.toByte() && bytes[1] == 0xd8.toByte() && bytes[2] == 0xff.toByte()
    }

    private fun usableJpeg(bytes: ByteArray): Boolean {
        if (!hasJpegSignature(bytes)) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        return bounds.outWidth >= MIN_WIDTH &&
            bounds.outHeight >= MIN_HEIGHT &&
            hasContrast(bytes, maxOf(bounds.outWidth, bounds.outHeight))
    }

    private fun hasContrast(bytes: ByteArray, side: Int): Boolean {
        val sample =
            BitmapFactory.Options().apply { inSampleSize = (side / SAMPLE_SIDE).coerceAtLeast(1) }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, sample) ?: return false
        return try {
            val brightness =
                (0 until SAMPLE_COUNT).map { index ->
                    val pixel =
                        bitmap.getPixel(
                            index % GRID_SIDE * bitmap.width / GRID_SIDE,
                            index / GRID_SIDE * bitmap.height / GRID_SIDE,
                        )
                    ((pixel shr RED_SHIFT and CHANNEL_MASK) * RED_WEIGHT +
                        (pixel shr GREEN_SHIFT and CHANNEL_MASK) * GREEN_WEIGHT +
                        (pixel and CHANNEL_MASK)) / WEIGHT_SUM
                }
            brightness.count { it > DARK_THRESHOLD } >= MIN_LIT_SAMPLES &&
                brightness.max() - brightness.min() >= MIN_CONTRAST
        } finally {
            bitmap.recycle()
        }
    }

    private fun save(card: VideoCard, bytes: ByteArray): String? =
        synchronized(writes) {
            val destination = file(card) ?: return@synchronized null
            val folder = destination.parentFile ?: return@synchronized null
            if (!folder.isDirectory && !folder.mkdirs()) return@synchronized null
            if (!destination.isFile) {
                val temp = File.createTempFile("cover-", ".tmp", folder)
                try {
                    temp.writeBytes(bytes)
                    if (!temp.renameTo(destination)) return@synchronized null
                } finally {
                    temp.delete()
                }
                var budget = CACHE_MIB * KIB * KIB - bytes.size
                folder
                    .listFiles { candidate ->
                        candidate.extension == "jpg" && candidate != destination
                    }
                    ?.sortedByDescending { it.lastModified() }
                    ?.forEachIndexed { index, candidate ->
                        val size = candidate.length()
                        if (index >= RETAINED_FILES || size > budget) candidate.delete()
                        else budget -= size
                    }
            }
            destination.posterUrl()
        }
}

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

/** Decode site posters before handing them to the home adapter. */
internal class NoodleHomePosters(
    cacheDirectory: File?,
    private val detail: suspend (String) -> Document,
) {
    private val directory = cacheDirectory?.let { File(it, "noodle-home-jpegs") }
    private val visible = Semaphore(24)
    private val background = Semaphore(8)
    private val writes = Any()
    private val client by lazy {
        app.baseClient.newBuilder().dispatcher(Dispatcher().apply {
            maxRequests = 32
            maxRequestsPerHost = 28
        }).build()
    }

    suspend fun prepare(cards: List<VideoCard>, prefetch: Boolean = false): List<VideoCard> {
        val permits = if (prefetch) background else visible

        suspend fun prepareBatch(batch: List<VideoCard>, budget: Long): List<VideoCard> = coroutineScope {
            batch.map { card ->
                async {
                    if (cached(card) != null) return@async card
                    val poster = RequestLimits.optional(budget) { permits.withPermit { resolve(card) } }
                    if (poster == null) card else card.copy(poster = poster)
                }
            }.awaitAll()
        }

        val preferred = prepareBatch(cards.take(LEADING_COVERS), 2500)
        if (preferred.all { cached(it) != null }) return preferred + cards.drop(LEADING_COVERS)

        // Keep the row intact. Move a replacement forward only after decoding its actual JPEG.
        val alternates = prepareBatch(cards.drop(LEADING_COVERS).take(4), 2100)
        val (ready, remaining) = (preferred + alternates).partition { cached(it) != null }
        return ready + remaining + cards.drop(preferred.size + alternates.size)
    }

    fun readyFirst(cards: List<VideoCard>): List<VideoCard> {
        val candidates = cards.take(LEADING_COVERS + 4)
        val (ready, remaining) = candidates.partition { cached(it) != null }
        return ready + remaining + cards.drop(candidates.size)
    }

    private fun file(card: VideoCard): File? {
        val cache = directory ?: return null
        val key = MessageDigest.getInstance("SHA-256").digest(NoodleCatalogue.identity(card.url).toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(cache, "$key.jpg")
    }

    private fun File.posterUrl() = toURI().toASCIIString().replaceFirst("file:/", "file:///")

    fun cached(card: VideoCard) = file(card)?.takeIf { it.isFile && it.length() > 0 }?.posterUrl()

    private suspend fun resolve(card: VideoCard): String? {
        if (cached(card) != null) return card.poster
        val origin = card.url.toHttpUrlOrNull()?.newBuilder()?.encodedPath("/")?.query(null)?.fragment(null)
            ?.build()?.toString() ?: card.url
        val tried = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

        suspend fun image(url: String, budget: Long): String? {
            if (!tried.add(url)) return null
            return if (verify(card, url, Network.imageHeaders(url, origin), budget)) url else null
        }

        val listing = card.poster?.let { NoodleSearchPosters.directImage(it) ?: it }
        val larger = largerPreview(card)
        return coroutineScope {
            val listingImage = async {
                larger?.let { image(it, 850) } ?: listing?.let { image(it, 650) }
            }
            val declared = async {
                val page = RequestLimits.optional(1000) { detail(card.url) } ?: return@async null
                if (NoodleCatalogue.identity(page.baseUri()) != NoodleCatalogue.identity(card.url)) return@async null
                NoodleSearchPosters.publishedImages(page)
                    .flatMap { listOfNotNull(NoodleSearchPosters.directImage(it), it) }
                    .firstNotNullOfOrNull { image(it, 650) }
            }
            val (ready, other) = select {
                listingImage.onAwait { it to declared }
                declared.onAwait { it to listingImage }
            }
            if (ready == null) other.await()
            else ready.also { other.cancel() }
        }
    }

    suspend fun verify(card: VideoCard, url: String, headers: Map<String, String>, budget: Long): Boolean =
        RequestLimits.optional(budget) {
            val request = Request.Builder().url(url).apply {
                headers.forEach { (name, value) -> header(name, value) }
            }.build()
            val bytes = Network.read(request, client) { response ->
                val body = response.body?.source() ?: return@read null
                if (!response.isSuccessful || body.request(1_048_577L)) null else body.readByteArray()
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
        if (url.host != "cdn2.pvvstream.pro" || path.size != 4 || path[0] != "videos" ||
            path[3] != "preview_320.jpg" || NoodleCatalogue.identity(card.url) != "watch:${path[1]}_${path[2]}"
        ) return null
        return url.newBuilder().setPathSegment(3, "preview_800.jpg").build().toString()
    }

    companion object {
        const val LEADING_COVERS = 3
    }

    private fun usableJpeg(bytes: ByteArray): Boolean {
        if (bytes.size < 3 || bytes[0] != 0xff.toByte() || bytes[1] != 0xd8.toByte() || bytes[2] != 0xff.toByte()) return false
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth < 96 || bounds.outHeight < 64) return false
        val sample = BitmapFactory.Options().apply { inSampleSize = (maxOf(bounds.outWidth, bounds.outHeight) / 160).coerceAtLeast(1) }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, sample) ?: return false
        return try {
            val brightness = (0 until 64).map { index ->
                val pixel = bitmap.getPixel(index % 8 * bitmap.width / 8, index / 8 * bitmap.height / 8)
                ((pixel shr 16 and 255) * 3 + (pixel shr 8 and 255) * 6 + (pixel and 255)) / 10
            }
            brightness.count { it > 20 } >= 8 && brightness.max() - brightness.min() >= 16
        } finally {
            bitmap.recycle()
        }
    }

    private fun save(card: VideoCard, bytes: ByteArray): String? = synchronized(writes) {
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
            var budget = 48L * 1024 * 1024 - bytes.size
            folder.listFiles { candidate -> candidate.extension == "jpg" && candidate != destination }
                ?.sortedByDescending { it.lastModified() }?.forEachIndexed { index, candidate ->
                    val size = candidate.length()
                    if (index >= 383 || size > budget) candidate.delete()
                    else budget -= size
                }
        }
        destination.posterUrl()
    }
}

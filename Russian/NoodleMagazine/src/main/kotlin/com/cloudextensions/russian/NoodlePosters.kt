package com.cloudextensions.russian

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.lagradost.cloudstream3.app
import okhttp3.Dispatcher
import okhttp3.Request
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

internal object NoodlePosters {
    private const val IMAGE_PROXY = "img.pvvstream.pro"
    private val alternatives = Collections.synchronizedMap(BoundedMap<String, Pair<Long, List<String>>>(256))
    private val wrappedListingImages = Collections.synchronizedMap(BoundedMap<String, String>(512))
    // The image proxy includes the upstream image host and path in the preview URL.
    private val wrappedPreview = Regex("""^/preview/[^/]+/[^/]+/[0-9]+/(sun[0-9]+(?:-[0-9]+)?\.(?:vkuserphoto\.ru|userapi\.com)|i\.mycdn\.me|iv\.okcdn\.ru)(/[^/].*)$""")
    private val legacyVkHost = Regex("""sun[0-9]+(?:-[0-9]+)?\.userapi\.com""")

    private val assetClient by lazy {
        app.baseClient.newBuilder().dispatcher(Dispatcher().apply {
            maxRequests = 20
            maxRequestsPerHost = 12
        }).build()
    }
    private val coverChecks = Semaphore(14)
    private val checkedCovers = Collections.synchronizedMap(BoundedMap<String, Pair<Long, Boolean>>(512))
    private val verifiedHomeImages = Collections.synchronizedMap(BoundedMap<String, Pair<Long, String>>(512))

    private suspend fun usableImage(
        url: String, headers: Map<String, String>, timeout: Long, video: String?, thumbnail: Boolean,
    ): Boolean? {
        // The JVM probe can inspect HTTP, but only Android can decode and inspect the pixels.
        if (ImagePrefetch.cacheDirectory() == null) return PosterRequests.check(url, headers, timeout)
        fun cached() = checkedCovers[url]?.takeIf {
            System.nanoTime() - it.first < TimeUnit.SECONDS.toNanos(if (it.second) 120 else 30)
        }?.second?.takeIf { !it || video == null || NoodleCoverCache.cached(video, home = thumbnail) != null }
        cached()?.let { return it }
        return coverChecks.withPermit {
            cached()?.let { return@withPermit it }
            RequestLimits.optional(timeout) {
                val request = Request.Builder().url(url).apply {
                    headers.forEach { (name, value) -> header(name, value) }
                }.build()
                val usable = Network.read(request, assetClient) { response ->
                    if (!response.isSuccessful) return@read if (response.code in listOf(401, 403, 404, 410)) false else null
                    val body = response.body?.source() ?: return@read false
                    if (body.request(1_048_577L)) return@read null
                    saveIfUsable(body.readByteArray(), video, thumbnail)
                }
                if (usable != null) checkedCovers[url] = System.nanoTime() to usable
                usable
            }
        }
    }

    private fun saveIfUsable(bytes: ByteArray, video: String?, thumbnail: Boolean): Boolean {
        val dimensions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, dimensions)
        if (dimensions.outWidth < 96 || dimensions.outHeight < 64) return false
        val reduced = BitmapFactory.Options().apply {
            inSampleSize = (maxOf(dimensions.outWidth, dimensions.outHeight) / 160).coerceAtLeast(1)
        }
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, reduced) ?: return false
        return try {
            with(NoodleCoverCache) {
                bitmap.usableAsCover().also { usable ->
                    if (usable && video != null) {
                        val cover = if (thumbnail && !bytes.hasJpegSignature()) {
                            val buffer = ByteArrayOutputStream()
                            if (bitmap.compress(Bitmap.CompressFormat.JPEG, 86, buffer)) buffer.toByteArray() else bytes
                        } else bytes
                        saveCover(video, cover, thumbnail)
                    }
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    fun importHomeThumbnail(video: String, poster: String?) {
        if (poster == null) return
        for (image in imageSources(poster)) {
            val downloaded = NoodleHostCoverCache.read(image) ?: continue
            if (saveIfUsable(downloaded, video, thumbnail = true) && NoodleCoverCache.cached(video, home = true) != null) return
        }
    }

    private fun originalImage(poster: String): String? {
        val uri = try { URI(poster) } catch (_: java.net.URISyntaxException) { return null }
        if (uri.host != IMAGE_PROXY) return null
        val match = wrappedPreview.matchEntire(uri.rawPath.orEmpty()) ?: return null
        val (host, path) = match.destructured
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return Metadata.imageUrl(poster, "https://$host$path$query")
    }

    fun listingImage(image: String?): String? {
        if (image == null || originalImage(image) == null) return image
        return imageSources(image).first().also { preferred -> wrappedListingImages[preferred] = image }
    }

    // Noodle publishes two sizes under the same video ID on this CDN.
    private fun cdnSize(video: String, listing: String?, size: Int): String? {
        val image = listing?.toHttpUrlOrNull() ?: return null
        val parts = image.pathSegments
        if (image.host != "cdn2.pvvstream.pro" || parts.size != 4 ||
            parts.first() != "videos" || parts.last() !in setOf("preview_320.jpg", "preview_800.jpg") ||
            NoodleCatalogue.identity(video) != "watch:${parts[1]}_${parts[2]}") return null
        return image.newBuilder().setPathSegment(3, "preview_${size}.jpg").build().toString()
    }

    fun homeListingImage(url: String, poster: String?): String? {
        verifiedHomeImages[NoodleCatalogue.identity(url)]?.takeIf {
            System.nanoTime() - it.first < TimeUnit.MINUTES.toNanos(2)
        }?.second?.let { return it }
        val listing = listingImage(poster)
        val declared = remembered(url).orEmpty().mapNotNull(::listingImage)
        val candidates = declared + listOfNotNull(cdnSize(url, listing, 800), listing, cdnSize(url, listing, 320))
        fun state(image: String) = checkedCovers[image]?.takeIf {
            System.nanoTime() - it.first < TimeUnit.SECONDS.toNanos(if (it.second) 120 else 30)
        }?.second
        return candidates.firstOrNull { state(it) == true }
            ?: candidates.firstOrNull { state(it) != false }
            ?: listing
    }

    fun hasDirectThumbnail(image: String?): Boolean {
        if (image == null) return false
        val host = image.toHttpUrlOrNull()?.host
        return originalImage(image) != null || wrappedListingImages.containsKey(image) ||
            host?.endsWith(".vkuserphoto.ru") == true || host?.let(legacyVkHost::matches) == true ||
            host == "i.mycdn.me" || host == "iv.okcdn.ru"
    }

    private fun imageSources(image: String): List<String> {
        val original = originalImage(image) ?: image
        val mirror = original.toHttpUrlOrNull()?.takeIf { legacyVkHost.matches(it.host) }
            ?.let { it.newBuilder().host(it.host.removeSuffix(".userapi.com") + ".vkuserphoto.ru").build().toString() }
        return listOfNotNull(mirror, original, image, wrappedListingImages[image]).distinct()
    }

    fun remember(url: String, page: Document): List<String> {
        val base = page.baseUri().ifBlank { url }
        if (NoodleCatalogue.identity(base) != NoodleCatalogue.identity(url)) return emptyList()
        val playlists = NoodlePlayback.playlists(page)
        val thumbnail = Metadata.ownVideo(page)?.opt("thumbnailUrl")
        val structured = if (thumbnail is JSONArray) {
            (0 until thumbnail.length()).map { thumbnail.opt(it) }
        } else listOf(thumbnail)
        val images = structured.mapNotNull {
            when (it) {
                is String -> it
                is JSONObject -> it.optString("url").ifBlank { it.optString("contentUrl").ifBlank { it.optString("@id") } }
                else -> null
            }
        } + page.select("meta[property=og:image], meta[name=og:image], meta[property=og:image:secure_url], meta[name=twitter:image], link[rel=image_src], video[poster]").map {
            it.attr("content").ifBlank { it.attr("href").ifBlank { it.attr("poster") } }
        } + playlists.map { it.optString("image") }
        return images.mapNotNull { Metadata.imageUrl(base, it) }.distinct().also {
            alternatives[NoodleCatalogue.identity(url)] = System.nanoTime() to it
        }
    }

    private fun remembered(url: String) = alternatives[NoodleCatalogue.identity(url)]?.takeIf {
        System.nanoTime() - it.first < TimeUnit.MINUTES.toNanos(2)
    }?.second

    suspend fun resolve(
        source: NoodlePosterSource, url: String, poster: String?, headers: Map<String, String>, fastHome: Boolean = false,
        refreshPage: (suspend () -> Document)? = null,
    ): String? {
        NoodleCoverCache.cached(url, home = fastHome)?.let { return it }
        if (poster?.startsWith("file:") == true) return poster
        val saved = remembered(url)
        val tried = ConcurrentHashMap.newKeySet<String>()
        var pendingDirect: String? = null
        suspend fun verified(candidates: List<String>, timeout: Long, cacheOriginal: Boolean): String? = coroutineScope {
            val images = candidates.flatMap(::imageSources).distinct().filterNot(tried::contains)
                .sortedBy(::isProxy).take(5).filter(tried::add)
            val pending = mutableSetOf<String>()
            val results = Channel<Pair<String, Boolean?>>(images.size)
            val checks = images.map { image ->
                launch {
                    val requestHeaders = if (image == poster) headers else Network.replacementImageHeaders(image, url, headers)
                    val cacheVideo = url.takeIf { cacheOriginal || fastHome }
                    results.send(image to usableImage(image, requestHeaders, timeout, cacheVideo, thumbnail = fastHome || !cacheOriginal))
                }
            }
            try {
                repeat(checks.size) {
                    val (image, available) = results.receive()
                    if (available == true) {
                        if (fastHome) verifiedHomeImages[NoodleCatalogue.identity(url)] = System.nanoTime() to image
                        return@coroutineScope NoodleCoverCache.cached(url, home = fastHome) ?: image
                    }
                    if (available == null && !isProxy(image)) pending += image
                }
                if (!fastHome && pendingDirect == null) pendingDirect = images.firstOrNull(pending::contains)
                null
            } finally {
                checks.forEach { it.cancel() }
            }
        }
        suspend fun detailImages(timeout: Long) = saved ?: RequestLimits.optional(timeout) {
            remember(url, source.posterPage(url))
        }.orEmpty()

        if (!fastHome) {
            val declared = detailImages(2300)
            return verified(declared, 1500, cacheOriginal = true)
                ?: verified(listOfNotNull(poster), 1100, cacheOriginal = false)
                ?: pendingDirect ?: listingImage(poster)
        }

        val player = cdnSize(url, poster, 800)
        if (player != null) {
            verified(listOfNotNull(player, cdnSize(url, poster, 320)), 2100, cacheOriginal = true)?.let { return it }
        }

        val ready = coroutineScope {
            val detail = async {
                val published = detailImages(2600)
                val displayPoster = homeListingImage(url, poster)
                if (displayPoster != null) {
                    ImagePrefetch.warm(displayPoster, Network.replacementImageHeaders(displayPoster, url, headers))
                }
                verified(published, 3700, cacheOriginal = true)
            }
            val listing = async {
                verified(listOfNotNull(poster), 2100, cacheOriginal = false)
            }
            val (first, other) = select {
                detail.onAwait { it to listing }
                listing.onAwait { it to detail }
            }
            if (first != null) {
                other.cancel()
                first
            } else other.await()
        }
        if (ready != null) return ready

        // An older catalogue may hold an expired image proxy URL. Re-read the same video's metadata.
        if (refreshPage != null && (hasDirectThumbnail(poster) || remembered(url).isNullOrEmpty() ||
                remembered(url).orEmpty().any(::hasDirectThumbnail))
        ) {
            val fresh = RequestLimits.optional(1300) { remember(url, refreshPage()) }
            verified(fresh.orEmpty(), 1200, cacheOriginal = true)?.let { return it }
        }
        return homeListingImage(url, poster)
    }

    private fun isProxy(image: String): Boolean = image.toHttpUrlOrNull()?.host == IMAGE_PROXY
}

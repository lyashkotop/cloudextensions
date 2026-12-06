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
import kotlinx.coroutines.delay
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
    private val timelineTracks = Collections.synchronizedMap(BoundedMap<String, String>(256))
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

    fun homeListingImage(url: String, poster: String?): String? {
        verifiedHomeImages[NoodleCatalogue.identity(url)]?.takeIf {
            System.nanoTime() - it.first < TimeUnit.MINUTES.toNanos(2)
        }?.second?.let { return it }
        val listing = listingImage(poster)
        val declared = remembered(url).orEmpty().mapNotNull(::listingImage)
        val directPlayer = declared.firstOrNull(::hasDirectThumbnail)
        val candidates = listOfNotNull(directPlayer, listing) + declared
        fun state(image: String) = checkedCovers[image]?.takeIf {
            System.nanoTime() - it.first < TimeUnit.SECONDS.toNanos(if (it.second) 120 else 30)
        }?.second
        return candidates.firstOrNull { state(it) == true }
            ?: listing?.takeIf { hasDirectThumbnail(it) && state(it) != false }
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
        val baseHost = base.toHttpUrlOrNull()?.host
        for (playlist in playlists) {
            val tracks = playlist.optJSONArray("tracks") ?: continue
            val track = (0 until tracks.length()).firstNotNullOfOrNull { index ->
                val item = tracks.optJSONObject(index) ?: return@firstNotNullOfOrNull null
                if (item.optString("kind") != "thumbnails") return@firstNotNullOfOrNull null
                Metadata.imageUrl(base, item.optString("file"))?.toHttpUrlOrNull()?.takeIf {
                    it.isHttps && it.host == baseHost && it.encodedPath.startsWith("/vtt/")
                }?.toString()
            }
            if (track != null) {
                timelineTracks[NoodleCatalogue.identity(url)] = track
                break
            }
        }
        val thumbnail = Metadata.ownVideo(page)?.opt("thumbnailUrl")
        val structured = if (thumbnail is JSONArray) {
            (0 until thumbnail.length()).map { thumbnail.opt(it) }
        } else listOf(thumbnail)
        val images = playlists.map { it.optString("image") } + structured.mapNotNull {
            when (it) {
                is String -> it
                is JSONObject -> it.optString("url").ifBlank { it.optString("contentUrl") }
                else -> null
            }
        } + page.select("meta[property=og:image], meta[property=og:image:secure_url], meta[name=twitter:image], link[rel=image_src], video[poster]").map {
            it.attr("content").ifBlank { it.attr("href").ifBlank { it.attr("poster") } }
        }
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
                    results.send(image to usableImage(image, requestHeaders, timeout, cacheVideo, thumbnail = !cacheOriginal))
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

        val ready = coroutineScope {
            val declared = async { detailImages(2600) }
            val results = Channel<String?>(3)
            val checks = listOf(
                launch { results.send(verified(listOfNotNull(poster), 2100, cacheOriginal = false)) },
                launch { results.send(verified(declared.await(), 1800, cacheOriginal = true)) },
                launch {
                    delay(if (hasDirectThumbnail(poster)) 1700 else 850)
                    declared.await()
                    val track = timelineTracks[NoodleCatalogue.identity(url)]
                    val thumbnail = if (track != null && ImagePrefetch.cacheDirectory() != null) {
                        RequestLimits.optional(3600) {
                            NoodleTimelineThumbnails.save(url, track, headers, assetClient) { sheet ->
                                imageSources(sheet).filter { image ->
                                    image.toHttpUrlOrNull()?.isHttps == true &&
                                        (isProxy(image) || hasDirectThumbnail(image))
                                }
                            }
                        }
                    } else null
                    results.send(thumbnail)
                },
            )
            try {
                repeat(checks.size) { results.receive()?.let { return@coroutineScope it } }
                null
            } finally {
                declared.cancel()
                checks.forEach { it.cancel() }
            }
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

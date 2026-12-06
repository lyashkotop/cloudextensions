package com.cloudextensions.russian

import android.graphics.BitmapFactory
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.app
import okhttp3.Dispatcher
import okhttp3.Request
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import java.net.URI
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

interface NoodlePosterSource : PosterSource {
    override val posterTimeoutMs: Long get() = 5300
    val posterPlaybackReferer: String get() = ""
    val preferFrameOnPosterMismatch: Boolean get() = false

    fun hasConflictingNoodlePosters(url: String): Boolean =
        preferFrameOnPosterMismatch && NoodlePosters.candidates(url)?.conflictingPosters == true
    override suspend fun resolveHomePoster(url: String, poster: String?, headers: Map<String, String>): String? =
        NoodlePosters.resolve(this, url, poster, headers, fastHome = true)

    suspend fun searchCategoryPage(category: String, page: Int): SearchResponseList? = null

    override suspend fun resolvePoster(url: String, poster: String?, headers: Map<String, String>): String? =
        NoodlePosters.resolve(this, url, poster, headers)

    suspend fun posterPage(url: String): Document

    fun rememberNoodlePosters(url: String, page: Document) {
        NoodlePosters.remember(url, page)
    }
}

/** Both language variants use the same catalogue and detail image fields. */
internal object NoodlePosters {
    data class Candidates(
        val images: List<String>, val track: String?, val videos: List<String>, val conflictingPosters: Boolean,
    )
    private val alternatives = Collections.synchronizedMap(BoundedMap<String, Pair<Long, Candidates>>(256))
    private val wrappedListingImages = Collections.synchronizedMap(BoundedMap<String, String>(512))
    // The image proxy includes the upstream image host and path in the preview URL.
    private val wrappedPreview = Regex("""^/preview/[^/]+/[^/]+/[0-9]+/(sun[0-9]+(?:-[0-9]+)?\.(?:vkuserphoto\.ru|userapi\.com)|i\.mycdn\.me|iv\.okcdn\.ru)(/[^/].*)$""")
    private val previewPattern = Regex("""(?i)(?:^|[/_ .-])(?:preview|trailer|ads?|preroll)(?:[/_ .-]|$)""")
    private val legacyVkHost = Regex("""sun[0-9]+(?:-[0-9]+)?\.userapi\.com""")
    private val catalogueHosts = setOf("tyler-brown.com", "hot.tyler-brown.com", "noodlemagazine.com")

    internal val assetClient by lazy {
        app.baseClient.newBuilder().dispatcher(Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 10
        }).build()
    }
    internal val storyboardClient by lazy {
        assetClient.newBuilder().dispatcher(Dispatcher().apply {
            maxRequests = 16
            maxRequestsPerHost = 10
        }).build()
    }
    private val coverChecks = Semaphore(8)
    private val checkedCovers = Collections.synchronizedMap(BoundedMap<String, Pair<Long, Boolean>>(512))

    suspend fun usableImage(
        url: String, headers: Map<String, String>, timeout: Long = 1250L, video: String? = null, home: Boolean = false,
    ): Boolean? {
        // The JVM probe can inspect HTTP, but only Android can decode and inspect the pixels.
        if (ImagePrefetch.cacheDirectory() == null) return PosterRequests.check(url, headers, timeout)
        fun cached() = checkedCovers[url]?.takeIf {
            System.nanoTime() - it.first < TimeUnit.MINUTES.toNanos(2)
        }?.second?.takeIf { !it || video == null || (if (home) StoryboardPosters.cachedHome(video) else StoryboardPosters.cached(video)) != null }
        cached()?.let { return it }
        return coverChecks.withPermit {
            cached()?.let { return@withPermit it }
            RequestLimits.optional(timeout) {
                val request = Request.Builder().url(url).apply {
                    headers.forEach { (name, value) -> header(name, value) }
                }.build()
                val usable = Network.read(request, assetClient) { response ->
                    if (!response.isSuccessful) return@read if (response.code in listOf(404, 410)) false else null
                    val body = response.body?.source() ?: return@read false
                    if (body.request(1_048_577L)) return@read null
                    val bytes = body.readByteArray()
                    val dimensions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, dimensions)
                    if (dimensions.outWidth < 96 || dimensions.outHeight < 64) return@read false
                    val reduced = BitmapFactory.Options().apply {
                        inSampleSize = (maxOf(dimensions.outWidth, dimensions.outHeight) / 160).coerceAtLeast(1)
                    }
                    val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, reduced) ?: return@read false
                    try {
                        with(StoryboardPosters) {
                            bitmap.usableAsCover().also { if (it && video != null) saveCover(video, bitmap, home) }
                        }
                    } finally { bitmap.recycle() }
                }
                if (usable != null) checkedCovers[url] = System.nanoTime() to usable
                usable
            }
        }
    }

    private fun originalImage(poster: String): String? {
        val uri = try { URI(poster) } catch (_: java.net.URISyntaxException) { return null }
        if (uri.host != "img.pvvstream.pro") return null
        val match = wrappedPreview.matchEntire(uri.rawPath.orEmpty()) ?: return null
        val (host, path) = match.destructured
        val query = uri.rawQuery?.let { "?$it" }.orEmpty()
        return Metadata.imageUrl(poster, "https://$host$path$query")
    }

    fun listingImage(image: String?): String? {
        if (image == null || originalImage(image) == null) return image
        return imageSources(image).first().also { preferred -> wrappedListingImages[preferred] = image }
    }

    private fun imageSources(image: String): List<String> {
        val original = originalImage(image) ?: image
        val mirror = original.toHttpUrlOrNull()?.takeIf { legacyVkHost.matches(it.host) }
            ?.let { it.newBuilder().host(it.host.removeSuffix(".userapi.com") + ".vkuserphoto.ru").build().toString() }
        return listOfNotNull(mirror, original, image, wrappedListingImages[image]).distinct()
    }

    private suspend fun storyboardFrame(
        url: String, frames: List<StoryboardPosters.Frame>, headers: Map<String, String>,
    ): String? = coroutineScope {
        val results = Channel<String?>(frames.size)
        val checks = frames.map { frame ->
            launch {
                for (sheet in imageSources(frame.sheet)) {
                    val requestHeaders = Network.replacementImageHeaders(sheet, url, headers)
                    val cached = RequestLimits.optional(2500) {
                        StoryboardPosters.save(url, frame.copy(sheet = sheet), requestHeaders)
                    }
                    if (cached != null) {
                        results.send(cached)
                        return@launch
                    }
                }
                results.send(null)
            }
        }
        try {
            repeat(checks.size) { results.receive()?.let { return@coroutineScope it } }
            null
        } finally {
            checks.forEach { it.cancel() }
        }
    }

    fun candidates(url: String): Candidates? = alternatives[NoodleCatalogue.identity(url)]
        ?.takeIf { System.nanoTime() - it.first < TimeUnit.MINUTES.toNanos(2) }?.second

    fun remember(url: String, page: Document): Candidates {
        val base = page.baseUri().ifBlank { url }
        val playlists = NoodlePlayback.playlists(page)
        val pagePoster = Metadata.imageUrl(base, page.selectFirst("meta[property=og:image]")?.attr("content"))
        val playerPoster = playlists.firstNotNullOfOrNull { Metadata.imageUrl(base, it.optString("image")) }
        val conflictingPosters = pagePoster != null && playerPoster != null && pagePoster != playerPoster
        val thumbnail = Metadata.ownVideo(page)?.opt("thumbnailUrl")
        val structured = if (thumbnail is JSONArray) {
            (0 until thumbnail.length()).map { thumbnail.opt(it) }
        } else listOf(thumbnail)
        val images = structured.mapNotNull {
            when (it) {
                is String -> it
                is JSONObject -> it.optString("url").ifBlank { it.optString("contentUrl") }
                else -> null
            }
        } + page.select("meta[property=og:image], meta[property=og:image:secure_url], meta[name=twitter:image], link[rel=image_src], video[poster]").map {
            it.attr("content").ifBlank { it.attr("href").ifBlank { it.attr("poster") } }
        } + playlists.map { it.optString("image") }
        val baseHost = base.toHttpUrlOrNull()?.host
        val track = playlists.firstNotNullOfOrNull playlist@{ playlist ->
            val tracks = playlist.optJSONArray("tracks") ?: return@playlist null
            (0 until tracks.length()).firstNotNullOfOrNull entry@{ index ->
                val item = tracks.optJSONObject(index) ?: return@entry null
                if (item.optString("kind") != "thumbnails") return@entry null
                absolute(base, item.optString("file"))?.toHttpUrlOrNull()?.takeIf {
                    it.isHttps && it.encodedPath.startsWith("/vtt/") &&
                        (it.host == baseHost || baseHost in catalogueHosts && it.host in catalogueHosts)
                }?.toString()
            }
        }
        val videos = playlists.asSequence().flatMap { playlist ->
            val sources = playlist.optJSONArray("sources") ?: return@flatMap emptySequence()
            (0 until sources.length()).asSequence().mapNotNull(sources::optJSONObject)
        }.mapNotNull { entry ->
            val media = absolute(base, entry.optString("file").ifBlank { entry.optString("src") })
                ?.toHttpUrlOrNull() ?: return@mapNotNull null
            val label = entry.optString("label").trim()
            if (!media.isHttps || !media.encodedPath.endsWith(".mp4", true) ||
                previewPattern.containsMatchIn(media.encodedPath) || previewPattern.containsMatchIn(label)) return@mapNotNull null
            val height = label.removeSuffix("p").toIntOrNull()
            if (height != null && height !in 1..QualityLinks.MAX_HEIGHT) return@mapNotNull null
            (height ?: Int.MAX_VALUE) to media.toString()
        }.sortedWith(compareBy<Pair<Int, String>> { (_, url) ->
            url.toHttpUrlOrNull()?.host != "cdn.pvvstream.pro"
        }.thenBy { (height, _) ->
            // A 240p frame is large enough for a card and inexpensive to decode.
            when {
                height == 240 -> 0
                height < 240 -> 1
                else -> 2
            }
        }.thenBy { it.first })
            .map { it.second }.distinct().toList()
        return Candidates(images.mapNotNull { Metadata.imageUrl(base, it) }.distinct(), track, videos.take(3), conflictingPosters).also {
            alternatives[NoodleCatalogue.identity(url)] = System.nanoTime() to it
        }
    }

    suspend fun resolve(
        source: NoodlePosterSource, url: String, poster: String?, headers: Map<String, String>, fastHome: Boolean = false,
    ): String? {
        fun cachedCover() = if (fastHome) StoryboardPosters.cachedHome(url) else StoryboardPosters.cached(url)
        cachedCover()?.let { return it }
        val listing = if (fastHome) listingImage(poster) else null
        if (listing != null) {
            val listingHeaders = if (listing == poster) headers else Network.replacementImageHeaders(listing, url, headers)
            if (usableImage(listing, listingHeaders, timeout = 1_200L, video = url, home = true) == true) {
                return cachedCover() ?: listing
            }
        }
        val canGenerateFrame = ImagePrefetch.cacheDirectory() != null
        val comparePosters = !fastHome && source.preferFrameOnPosterMismatch && canGenerateFrame
        val saved = candidates(url) ?: if (comparePosters) {
            RequestLimits.optional(2_800L) { remember(url, source.posterPage(url)) }
        } else null
        val frameFirst = saved?.takeIf { comparePosters && it.conflictingPosters }
        if (frameFirst != null) {
            fromPlayer(url, frameFirst, headers, source.posterPlaybackReferer)?.let { return it }
        }
        val tried = listOfNotNull(listing).toMutableSet()
        var slowOriginal: String? = null
        suspend fun verified(candidates: List<String>, timeout: Long = 1200): String? = coroutineScope {
            val sources = candidates.associateWith(::imageSources)
            val originals = sources.flatMap { (image, options) -> options.filter { it != image } }.toSet()
            val images = sources.values.flatten().distinct().filterNot(tried::contains).take(5)
            val results = Channel<Pair<String, Boolean?>>(images.size)
            val checks = images.map { image ->
                tried += image
                launch {
                    val requestHeaders = if (image == poster) headers else Network.replacementImageHeaders(image, url, headers)
                    results.send(image to usableImage(image, requestHeaders, timeout, video = url.takeUnless { frameFirst != null }, home = fastHome))
                }
            }
            try {
                repeat(checks.size) {
                    val (image, available) = results.receive()
                    if (available == true) return@coroutineScope cachedCover() ?: image
                    if (available == null && image in originals) {
                        if (slowOriginal == null) slowOriginal = image
                    }
                }
                null
            } finally {
                checks.forEach { it.cancel() }
            }
        }
        // Keep the listing size when it works. Check the alternatives together so a slow CDN
        // cannot consume the entire budget before a valid cover is tried.
        val quickCheck = fastHome && poster != null && imageSources(poster).size == 1 && saved == null
        val declared = coroutineScope {
            val detail = if (saved == null && !quickCheck && !comparePosters) async {
                RequestLimits.optional(2800) { remember(url, source.posterPage(url)) }
            } else null
            verified(listOfNotNull(poster) + saved?.images.orEmpty(), if (quickCheck) 700 else 900)?.let {
                detail?.cancel()
                return@coroutineScope it to saved
            }
            null to (saved ?: detail?.await() ?: if (quickCheck && !comparePosters) RequestLimits.optional(1800) {
                remember(url, source.posterPage(url))
            } else null)
        }.let { (image, candidates) ->
            if (image != null) return image
            candidates
        }
        // A broken image host should not delay the frame from a separately working video CDN.
        return coroutineScope {
            val alternative = async { verified(declared?.images.orEmpty(), 850) }
            val screenshot = if (declared != null && canGenerateFrame && frameFirst == null) async {
                fromPlayer(url, declared, headers, source.posterPlaybackReferer)
            } else null
            alternative.await()?.also { screenshot?.cancel() } ?: screenshot?.await() ?: slowOriginal ?: poster
        }
    }

    suspend fun replaceCoverWithFrame(
        source: NoodlePosterSource, url: String, headers: Map<String, String>,
    ): String? {
        val declared = candidates(url) ?: RequestLimits.optional(2500) { remember(url, source.posterPage(url)) }
            ?: return null
        return fromPlayer(url, declared, headers, source.posterPlaybackReferer, replace = true)
    }

    private suspend fun fromPlayer(
        url: String, declared: Candidates, headers: Map<String, String>, referer: String, replace: Boolean = false,
    ): String? = coroutineScope {
        val results = Channel<String?>(2)
        val track = launch { results.send(RequestLimits.optional(4200) {
            val trackUrl = declared.track ?: return@optional null
            val request = Request.Builder().url(trackUrl).header("Referer", url)
                .header("User-Agent", Network.USER_AGENT).build()
            val text = Network.read(request, storyboardClient) { response ->
                if (!response.isSuccessful) return@read null
                val body = response.body?.source() ?: return@read null
                if (body.request(1_048_577L)) null else body.readUtf8()
            } ?: return@optional null
            val frames = StoryboardPosters.frames(text, trackUrl)
            storyboardFrame(url, frames, headers)
        }) }
        val frame = launch { results.send(RequestLimits.optional(4700) {
            if (declared.videos.isEmpty()) null
            else StoryboardPosters.fromVideo(url, declared.videos, referer, replace)
        }) }
        try {
            results.receive() ?: results.receive()
        } finally {
            track.cancel()
            frame.cancel()
        }
    }
}

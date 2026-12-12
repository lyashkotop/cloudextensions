package com.cloudextensions.russian

import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.nodes.Document

private const val VALUE_GROUP = 3
private const val CONFIRM_MS = 1400L
private const val PROBE_MS = 1100L
private const val MAX_DECLARED_LINKS = 4
private const val CONFIRM_WAIT_MS = 1600L
private const val PROBE_WAIT_MS = 1200L
private const val PROBE_CONCURRENCY = 4
private const val EXTRACT_MS = 5000L
private const val CHILD_PAGE_MS = 6500L
private const val PLAYER_LIMIT_MS = 20_000L

/**
 * Extract only source-provided URLs and quality labels. Host libraries are not copied into the
 * plugin.
 */
object Playback {
    data class Source(val url: String, val label: String? = null)

    fun streamType(url: String, contentType: String? = null): ExtractorLinkType {
        val mime = contentType.orEmpty().substringBefore(';').trim().lowercase()
        val uri =
            try {
                java.net.URI(url)
            } catch (_: Exception) {
                null
            }
        return when {
            mime.contains("mpegurl") ||
                uri?.path.orEmpty().endsWith(".m3u8", true) ||
                uri?.query.orEmpty().split('&').any { it == "hls=1" } -> ExtractorLinkType.M3U8
            mime == "application/dash+xml" || uri?.path.orEmpty().endsWith(".mpd", true) ->
                ExtractorLinkType.DASH
            else -> ExtractorLinkType.VIDEO
        }
    }

    private val media = Regex("(?i)(?:/get_file/|\\.(?:m3u8|mp4|webm|m4v|mov|mpd)(?:[/?#&]|$))")
    private val advertisement =
        Regex("(?i)(?:^|[/_.-])(?:ads?|vast|preroll|postroll|advert)(?:[/_.?-]|$)")
    private val resolutionTitle = Regex("""(?i)\d{3,4}p|[48]k""")
    private val variables =
        Regex("""\b(video_(?:alt_)?url\d*(?:_text)?|contentUrl)\s*[=:]\s*(['"])(.*?)\2""")

    private fun playable(url: String): Boolean {
        if (!url.startsWith("http") || advertisement.containsMatchIn(url)) return false
        if (media.containsMatchIn(url)) return true
        val address = url.toHttpUrlOrNull() ?: return false
        if (!address.isHttps) return false
        return when (address.host) {
            "s.cdn3x.com" -> address.encodedPath == "/get-playlist"
            "www.milffox.com",
            "www.definebabe.com" -> address.encodedPath == "/player/get_video.php"
            else -> false
        }
    }

    private fun unescape(raw: String): String =
        try {
            org.json.JSONTokener("\"" + raw.replace("\\'", "'") + "\"").nextValue() as? String
                ?: raw
        } catch (_: Exception) {
            raw.replace("\\/", "/").replace("&amp;", "&")
        }

    fun sources(page: Document): List<Source> {
        val result = mutableListOf<Source>()
        for (e in
            page.select(
                "video source[src],video[src],meta[property=og:video],meta[property=og:video:url]," +
                    "meta[property=og:video:secure_url]"
            )) {
            if (
                e.closest(
                    "a[href],.tuba,.video-card,.tiled_item,.related,.related-videos,#related-videos," +
                        "#list_videos_related_videos"
                ) != null
            )
                continue
            val url =
                absolute(page.baseUri(), e.attr("src").ifBlank { e.attr("content") }) ?: continue
            if (playable(url)) {
                val label =
                    e.attr("label")
                        .ifBlank { e.attr("res") }
                        .ifBlank {
                            e.attr("title")
                                .trim()
                                .takeIf { e.tagName() == "source" && resolutionTitle.matches(it) }
                                .orEmpty()
                        }
                result +=
                    Source(
                        url,
                        if (label.equals("8k", true)) "4320p" else label.takeIf(String::isNotBlank),
                    )
            }
        }
        // Modern Next.js players declare only this video's sources in pageProps.firstVideo.
        AggregatorVideo.video(page)?.let { video ->
            val list = video.optJSONArray("sources")
            val entries = mutableListOf<JSONObject>()
            video.optJSONObject("source")?.let { entries += it }
            if (list != null)
                for (i in 0 until list.length()) list.optJSONObject(i)?.let { entries += it }
            for (item in entries) {
                val url = absolute(page.baseUri(), item.optString("src")) ?: continue
                if (playable(url))
                    result += Source(url, item.optString("label").takeIf(String::isNotBlank))
            }
        }
        // Player-scoped source maps (e.g. Pornvio) provide explicit resolution keys.
        for (player in page.select("[data-sources]")) try {
            val map = JSONObject(player.attr("data-sources"))
            for (key in map.keys()) {
                val url = absolute(page.baseUri(), map.optString(key)) ?: continue
                if (playable(url)) result += Source(url, key)
            }
        } catch (_: Exception) {}
        for (script in page.select("script")) {
            val match =
                Regex("""\b(?:const|let|var)\s+sources\s*=\s*""").find(script.data()) ?: continue
            try {
                val data = JSONTokener(script.data().substring(match.range.last + 1)).nextValue()
                val entries =
                    when (data) {
                        is JSONObject -> listOf(data)
                        is JSONArray ->
                            (0 until data.length()).mapNotNull { data.optJSONObject(it) }
                        else -> emptyList()
                    }
                for (item in entries) {
                    val url =
                        absolute(
                            page.baseUri(),
                            item.optString("file").ifBlank { item.optString("src") },
                        ) ?: continue
                    if (playable(url))
                        result += Source(url, item.optString("label").takeIf(String::isNotBlank))
                }
            } catch (_: Exception) {}
        }
        val values =
            variables.findAll(page.html()).associate {
                it.groupValues[1] to unescape(it.groupValues[VALUE_GROUP])
            }
        val license =
            Regex("""license_code\s*:\s*(['"])([^'"]*)\1""").find(page.html())?.groupValues?.get(2)
        for ((key, value) in values) if (!key.endsWith("_text")) {
            val decoded = KvsUrls.decode(value, license) ?: continue
            val url = absolute(page.baseUri(), decoded) ?: continue
            if (playable(url)) result += Source(url, values["${key}_text"])
        }
        for (match in
            Regex("""html5player\.setVideo(HLS|UrlHigh|UrlLow)\(['"]([^'"]+)['"]""")
                .findAll(page.html())) {
            absolute(page.baseUri(), unescape(match.groupValues[2]))?.takeIf(::playable)?.let {
                result += Source(it)
            }
        }
        // Flowplayer stores its real sources as JSON in the player element.
        for (player in page.select(".flowplayer[data-item],[data-player-config]")) {
            try {
                val config =
                    JSONObject(
                        player.attr("data-item").ifBlank { player.attr("data-player-config") }
                    )
                val list = config.optJSONArray("sources") ?: continue
                for (i in 0 until list.length()) {
                    val item = list.optJSONObject(i) ?: continue
                    val url = absolute(page.baseUri(), unescape(item.optString("src"))) ?: continue
                    if (playable(url))
                        result += Source(url, item.optString("label").takeIf(String::isNotBlank))
                }
            } catch (_: Exception) {}
        }
        for (script in page.select("script")) {
            val assignment = Regex("""window\.playlist\s*=\s*""").find(script.data()) ?: continue
            try {
                val config =
                    JSONTokener(script.data().substring(assignment.range.last + 1)).nextValue()
                        as? JSONObject ?: continue
                val list = config.optJSONArray("sources") ?: continue
                for (i in 0 until list.length()) {
                    val item = list.optJSONObject(i) ?: continue
                    val url = absolute(page.baseUri(), item.optString("file")) ?: continue
                    if (playable(url))
                        result += Source(url, item.optString("label").takeIf(String::isNotBlank))
                }
            } catch (_: Exception) {}
        }
        for (script in page.select("script")) {
            val match =
                Regex("""["']?mediaDefinitions["']?\s*:\s*""").find(script.data()) ?: continue
            try {
                val list =
                    JSONTokener(script.data().substring(match.range.last + 1)).nextValue()
                        as? JSONArray ?: continue
                for (i in 0 until list.length()) {
                    val item = list.optJSONObject(i) ?: continue
                    val url = absolute(page.baseUri(), item.optString("videoUrl")) ?: continue
                    if (playable(url))
                        result +=
                            Source(
                                url,
                                item.optString("quality").takeIf { it.toIntOrNull() != null },
                            )
                }
            } catch (_: Exception) {}
        }
        val structured = Metadata.ownVideo(page)?.optString("contentUrl")
        absolute(page.baseUri(), structured)?.takeIf(::playable)?.let { result += Source(it) }
        result += EmbeddedPlayers.sources(page).filter { playable(it.url) }
        return result.distinctBy { it.url }
    }

    suspend fun links(
        name: String,
        origin: String,
        pageUrl: String,
        subtitles: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = resolveLinks(name, origin, pageUrl, subtitles, callback, false)

    suspend fun links(
        name: String,
        origin: String,
        pageUrl: String,
        subtitles: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        staticPlayerHost: String,
    ): Boolean = resolveLinks(name, origin, pageUrl, subtitles, callback, false, staticPlayerHost)

    suspend fun confirmedLinks(
        name: String,
        origin: String,
        pageUrl: String,
        subtitles: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        page: Document? = null,
    ): Boolean = resolveLinks(name, origin, pageUrl, subtitles, callback, true, loadedPage = page)

    private data class PlayerFrame(val url: String, val preferred: Boolean)

    private fun playerFrames(page: Document, preferPlayer: Boolean): List<PlayerFrame> {
        val embedded = absolute(page.baseUri(), Metadata.ownVideo(page)?.optString("embedUrl"))
        val excluded =
            if (preferPlayer) ".ad,.ads,.advertisement,.join-iframe,.related,.related-videos"
            else ".ad,.ads,.advertisement"
        val frames =
            page
                .select("iframe[src],iframe[data-src]")
                .filter { it.closest(excluded) == null }
                .mapNotNull { frame ->
                    val url =
                        absolute(
                            page.baseUri(),
                            frame.attr("data-src").ifBlank { frame.attr("src") },
                        ) ?: return@mapNotNull null
                    val path = url.toHttpUrlOrNull()?.encodedPath.orEmpty()
                    val player =
                        frame.hasAttr("allowfullscreen") ||
                            frame.id().contains("player", ignoreCase = true) ||
                            path.startsWith("/embed") ||
                            path.startsWith("/player")
                    PlayerFrame(url, player)
                } + listOfNotNull(embedded?.let { PlayerFrame(it, true) })
        val candidates =
            if (preferPlayer) frames.filter { it.preferred }.ifEmpty { frames } else frames
        return candidates.distinctBy { it.url }
    }

    /** Check identified static players before offering their catalogue cards. */
    suspend fun rejectMissingStaticMedia(
        page: Document,
        playerHost: String,
        requireConfirmation: Boolean = false,
    ) = coroutineScope {
        fun unverified() {
            if (requireConfirmation)
                throw ErrorLoadingException("Не удалось подтвердить файл видео")
        }

        val players =
            page
                .select("iframe[src], iframe[data-src]")
                .filter { it.closest(".ad,.ads,.advertisement") == null }
                .mapNotNull {
                    absolute(page.baseUri(), it.attr("data-src").ifBlank { it.attr("src") })
                }
                .filterNot(advertisement::containsMatchIn)
                .distinct()
        if (sources(page).isNotEmpty()) return@coroutineScope
        val url =
            players.singleOrNull()?.takeIf {
                java.net.URI(it).host?.removePrefix("www.") == playerHost
            } ?: return@coroutineScope
        val player =
            RequestLimits.optional(if (requireConfirmation) CONFIRM_MS else PROBE_MS) {
                Network.page(PageRequest(url), page.baseUri())
            }
        if (
            player == null ||
                java.net.URI(player.baseUri()).host?.removePrefix("www.") != playerHost
        ) {
            return@coroutineScope unverified()
        }
        val declared = sources(player)
        if (declared.isEmpty() || declared.size > MAX_DECLARED_LINKS)
            return@coroutineScope unverified()
        val referer = player.baseUri()
        val statuses =
            withTimeoutOrNull(if (requireConfirmation) CONFIRM_WAIT_MS else PROBE_WAIT_MS) {
                declared
                    .map { source ->
                        async {
                            MediaRequests.probe(source.url, referer, Network.headers(referer))
                                ?.status
                        }
                    }
                    .awaitAll()
            }
        if (
            statuses != null && statuses.all { it == HttpStatus.NOT_FOUND || it == HttpStatus.GONE }
        ) {
            throw ErrorLoadingException("Видео удалено или недоступно")
        }
        if (statuses.orEmpty().none { it != null && it in HttpStatus.OK..HttpStatus.SUCCESS_END })
            unverified()
    }

    /** True for media, false for a confirmed failure, null when the request timed out. */
    suspend fun checkDirectLink(link: ExtractorLink): Boolean? =
        MediaRequests.probe(link.url, link.referer, link.headers)?.let {
            it.status in HttpStatus.OK..HttpStatus.SUCCESS_END
        }

    suspend fun linksFromPage(
        name: String,
        origin: String,
        pageUrl: String,
        page: Document,
        declared: List<Source>,
        subtitles: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        useResolvedUrl: Boolean = false,
    ): Boolean =
        resolveLinks(
            name,
            origin,
            pageUrl,
            subtitles,
            callback,
            false,
            loadedPage = page,
            declared = declared,
            useResolvedUrl = useResolvedUrl,
        )

    private suspend fun resolveLinks(
        name: String,
        origin: String,
        pageUrl: String,
        subtitles: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
        requireConfirmed: Boolean,
        staticPlayerHost: String? = null,
        loadedPage: Document? = null,
        declared: List<Source> = emptyList(),
        useResolvedUrl: Boolean = false,
    ): Boolean {
        val page = loadedPage ?: Network.page(PageRequest(pageUrl), origin)
        val emitted = Collections.synchronizedSet(mutableSetOf<String>())
        fun accept(link: ExtractorLink) {
            if (playable(link.url) && emitted.add(link.url)) callback(link)
        }
        val rejected = mutableListOf<Int>()
        var unreachable = false
        var playerUrl = page.baseUri()
        val probeLimit = Semaphore(PROBE_CONCURRENCY)
        suspend fun verifySources(
            sources: List<Source>,
            referer: String,
            headers: Map<String, String>,
            confirmed: Boolean = requireConfirmed,
        ): List<Int?> = coroutineScope {
            val probes =
                sources
                    .asSequence()
                    .filter { playable(it.url) }
                    .distinctBy { it.url }
                    .map { source ->
                        async {
                            source to
                                probeLimit.withPermit {
                                    MediaRequests.probe(source.url, referer, headers)
                                }
                        }
                    }
                    .toList()
                    .awaitAll()
            probes.map { (source, probe) ->
                val status = probe?.status
                val target = probe?.url?.takeIf { useResolvedUrl && playable(it) } ?: source.url
                when {
                    status == null && confirmed -> unreachable = true
                    status != null && status !in HttpStatus.OK..HttpStatus.SUCCESS_END ->
                        rejected += status
                    else ->
                        accept(
                            newExtractorLink(
                                name,
                                name,
                                target,
                                streamType(probe?.url ?: source.url, probe?.mime),
                            ) {
                                this.referer = referer
                                this.headers = headers
                                quality = getQualityFromName(source.label)
                            }
                        )
                }
                status?.takeUnless { it in HttpStatus.OK..HttpStatus.SUCCESS_END }
            }
        }
        suspend fun resolve(document: Document, referer: String): Int? {
            val headers = Network.headers(referer)
            if (requireConfirmed) {
                if (PartnerPlayers.requiresPaidAccess(document)) {
                    throw ErrorLoadingException("Сервер ограничил доступ к полной версии видео")
                }
                val publisher = PartnerPlayers.playbackReferer(document)
                verifySources(
                    PartnerPlayers.sources(document, publisher),
                    publisher,
                    Network.headers(publisher),
                )
                if (emitted.isNotEmpty()) return null
            }
            val statuses = verifySources(sources(document), referer, headers)
            verifySources(EmbeddedPlayers.abSources(document), referer, headers)
            // Pornhub declares an MP4 catalogue URL in mediaDefinitions, not a video file.
            for (script in document.select("script")) {
                val match =
                    Regex("""["']?mediaDefinitions["']?\s*:\s*""").find(script.data()) ?: continue
                val list =
                    try {
                        JSONTokener(script.data().substring(match.range.last + 1)).nextValue()
                            as? JSONArray
                    } catch (_: Exception) {
                        null
                    } ?: continue
                for (i in 0 until list.length()) {
                    val entry = list.optJSONObject(i) ?: continue
                    val endpoint =
                        absolute(document.baseUri(), entry.optString("videoUrl")) ?: continue
                    if (playable(endpoint) || !endpoint.contains("/video/get_media")) continue
                    val raw =
                        RequestLimits.optional(EXTRACT_MS) {
                            Network.page(PageRequest(endpoint), referer).wholeText()
                        } ?: continue
                    val streams =
                        try {
                            JSONArray(raw)
                        } catch (_: Exception) {
                            continue
                        }
                    val variants =
                        (0 until streams.length()).mapNotNull { index ->
                            val item = streams.optJSONObject(index) ?: return@mapNotNull null
                            val url =
                                absolute(endpoint, item.optString("videoUrl"))
                                    ?: return@mapNotNull null
                            Source(url, item.optString("quality"))
                        }
                    verifySources(variants, referer, headers)
                }
            }
            return statuses.firstOrNull()?.takeIf {
                statuses.all { code -> code == HttpStatus.NOT_FOUND || code == HttpStatus.GONE }
            }
        }
        if (declared.isNotEmpty()) {
            verifySources(
                declared,
                page.baseUri(),
                Network.headers(page.baseUri()),
                confirmed = true,
            )
            if (emitted.isNotEmpty()) return true
        }
        resolve(page, page.baseUri())
        if (emitted.isNotEmpty()) return true
        var missingStaticFile: Int? = null
        var unresolvedFrame = false
        var preferredPlayer: String? = null
        val players = playerFrames(page, preferPlayer = requireConfirmed)
        suspend fun tryExtractor(url: String, referrer: String) {
            val candidates = Collections.synchronizedList(mutableListOf<ExtractorLink>())
            try {
                loadExtractor(url, referrer, subtitles) { link ->
                    if (requireConfirmed) candidates += link else accept(link)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {} catch (_: LinkageError) {}
            if (requireConfirmed)
                coroutineScope {
                    candidates
                        .filter { playable(it.url) }
                        .distinctBy { it.url }
                        .map { link ->
                            async { link to probeLimit.withPermit { checkDirectLink(link) } }
                        }
                        .awaitAll()
                        .forEach { (link, confirmed) -> if (confirmed == true) accept(link) }
                }
        }
        for ((url, preferred) in players) {
            if (
                url == pageUrl ||
                    advertisement.containsMatchIn(url) ||
                    java.net.URI(url).host.orEmpty().contains("googletagmanager")
            )
                continue
            // An iframe may be an HTML player even when its path ends in .mp4.
            // Resolve that declared page before falling back to an Android WebView.
            var finalUrl = url
            try {
                val referer = if (requireConfirmed) page.baseUri() else pageUrl
                val child =
                    RequestLimits.optional(CHILD_PAGE_MS) {
                        Network.page(PageRequest(url), referer)
                    }
                if (child != null) {
                    finalUrl = child.baseUri()
                    val missingFile = resolve(child, finalUrl)
                    if (
                        missingFile != null &&
                            staticPlayerHost != null &&
                            java.net.URI(finalUrl).host?.removePrefix("www.") == staticPlayerHost
                    ) {
                        missingStaticFile = missingFile
                        continue
                    }
                    if (emitted.isEmpty())
                        EmbeddedPlayers.original(child)?.let { original ->
                            val source =
                                RequestLimits.optional(CHILD_PAGE_MS) {
                                    Network.page(PageRequest(original), finalUrl)
                                }
                            if (source != null) {
                                finalUrl = source.baseUri()
                                resolve(source, finalUrl)
                            }
                        }
                }
                if (emitted.isNotEmpty()) {
                    if (requireConfirmed) return true
                    continue
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {}
            unresolvedFrame = true
            if (preferred && preferredPlayer == null) preferredPlayer = finalUrl
            if (!requireConfirmed) playerUrl = finalUrl
            tryExtractor(finalUrl, if (requireConfirmed) page.baseUri() else pageUrl)
            if (requireConfirmed && emitted.isNotEmpty()) return true
        }
        if (emitted.isNotEmpty()) return true
        if (page.baseUri() != pageUrl) tryExtractor(page.baseUri(), origin)
        if (emitted.isNotEmpty()) return true
        if (!unresolvedFrame) missingStaticFile?.let { throw mediaError(it) }
        // Players whose URLs are computed in JavaScript are resolved by the host WebView.
        // The page's own player runs normally; no fabricated links or qualities are returned.
        val exposed = Collections.synchronizedList(mutableListOf<Source>())
        val script =
            """
            (function(){var out=[];if(typeof flashvars!=='undefined'&&flashvars){Object.keys(flashvars).forEach(function(k){if(/^video_(alt_)?url\d*${'$'}/.test(k)){var u=flashvars[k];if(typeof u==='string'&&/^https?:/.test(u))out.push({url:u,label:flashvars[k+'_text']||null});}});}document.querySelectorAll('video,video source').forEach(function(v){var u=v.currentSrc||v.src;if(u)out.push({url:u,label:v.getAttribute('label')});});return JSON.stringify(out);})()
        """
                .trimIndent()
        val resolver =
            WebViewResolver(
                interceptUrl = media,
                additionalUrls = listOf(media),
                useOkhttp = false,
                script = script,
                scriptCallback = { payload ->
                    try {
                        val raw = payload?.trim().orEmpty()
                        val decoded =
                            if (raw.startsWith('"'))
                                org.json.JSONTokener(raw).nextValue().toString()
                            else raw
                        val list = JSONArray(decoded)
                        for (i in 0 until list.length()) {
                            val item = list.optJSONObject(i) ?: continue
                            val url = item.optString("url")
                            if (playable(url))
                                exposed +=
                                    Source(url, item.optString("label").takeIf(String::isNotBlank))
                        }
                    } catch (_: Exception) {}
                },
                timeout = 18_000L,
            )
        if (requireConfirmed) playerUrl = preferredPlayer ?: page.baseUri()
        val playerReferer =
            if (!requireConfirmed) pageUrl
            else if (preferredPlayer != null) page.baseUri() else origin
        val captured =
            try {
                withTimeoutOrNull(PLAYER_LIMIT_MS) {
                    val headers =
                        Network.headers(if (requireConfirmed) playerReferer else playerUrl)
                    resolver.resolveUsingWebView(
                        playerUrl,
                        referer = playerReferer,
                        headers = headers,
                    )
                }
            } catch (e: NotImplementedError) {
                (missingStaticFile ?: rejected.firstOrNull())?.let { throw mediaError(it) }
                throw e
            }
        val requests = captured?.second.orEmpty().filter { playable(it.url.toString()) }
        verifySources(exposed.toList(), playerUrl, Network.headers(playerUrl))
        for (request in requests) {
            val headers =
                request.headers.toMap().filterKeys {
                    it.lowercase() !in
                        setOf("host", "connection", "content-length", "accept-encoding", "range")
                }
            verifySources(listOf(Source(request.url.toString())), playerUrl, headers)
        }
        val failure = missingStaticFile ?: rejected.firstOrNull()
        if (emitted.isEmpty() && failure != null) throw mediaError(failure)
        if (emitted.isEmpty() && requireConfirmed && unreachable)
            throw ErrorLoadingException("Сервер видео не ответил: нет подтверждённых потоков")
        return emitted.isNotEmpty()
    }

    internal fun mediaError(status: Int): ErrorLoadingException {
        val detail =
            when (status) {
                HttpStatus.UNAUTHORIZED,
                HttpStatus.FORBIDDEN -> "Сервер ограничил доступ к видео"
                HttpStatus.NOT_FOUND,
                HttpStatus.GONE -> "Файл видео удалён или недоступен"
                HttpStatus.UNSUPPORTED_MEDIA -> "Сервер вернул страницу или ответ без видеоданных"
                HttpStatus.TOO_MANY_REQUESTS -> "Сервер ограничил частоту запросов"
                in HttpStatus.SERVER_ERROR..HttpStatus.SERVER_ERROR_END ->
                    "Сервер видео временно недоступен"
                else -> "Сервер файла видео отклонил запрос"
            }
        return ErrorLoadingException("$detail (HTTP $status)")
    }

    internal fun missingMedia(error: ErrorLoadingException): Boolean =
        error.message in
            setOf(mediaError(HttpStatus.NOT_FOUND).message, mediaError(HttpStatus.GONE).message)
}

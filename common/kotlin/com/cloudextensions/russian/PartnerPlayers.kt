package com.cloudextensions.russian

import com.lagradost.cloudstream3.app
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.nodes.Document

private const val PARAMETER_COUNT = 6
private const val PLAYER_TIMEOUT_MS = 4500L
private const val STREAM_TIMEOUT_MS = 5000L

/** Extract the current video's published configuration from supported player sites. */
object PartnerPlayers {
    private val videoPath = Regex("""^/video/(\d+)(?:/|$)""")
    private val playerVideoPath = Regex("""^/videos?[/\-](\d+)(?:/|$)""")
    private val pageConstants = Regex("""\bwindow\.constants\s*=\s*""")
    private val canonicalAbHosts =
        mapOf(
            "fupxy.com" to "fuxxx.com",
            "vid-bp.com" to "blackporn.tube",
            "vid-xj.com" to "xjav.tube",
            "videohclips.com" to "hclips.com",
            "videohdzog.com" to "hdzog.com",
            "videohotmovs.com" to "hotmovs.tube",
            "videopornl.com" to "pornl.com",
            "videotxxx.com" to "txxx.com",
            "videoupornia.com" to "upornia.com",
            "videovjav.com" to "vjav.com",
            "hdzog.tube" to "hdzog.com",
            "privatehomeclips.com" to "hclips.com",
            "txxx.me" to "txxx.com",
            "upornia.tube" to "upornia.com",
            "vjav.tube" to "vjav.com",
        )
    private val abPlayerHosts =
        canonicalAbHosts.keys +
            canonicalAbHosts.values +
            setOf("hotmovs.com", "voyeurhit.com", "vxxx.com")
    private val galleryPlayerHosts = setOf("eboblack.com", "hardporno.tube")
    private val ayloCdn =
        mapOf(
            "youporn.com" to ".ypncdn.com",
            "itsrealamateurs.com" to ".ypncdn.com",
            "stiefmutter.com" to ".ypncdn.com",
            "redtube.com" to ".rdtcdn.com",
            "tube8.com" to ".t8cdn.com",
        )
    private val defineBabeFiles =
        Regex("""\bPlayerjs\(\{id:"DF_player"[^{}]*?\bfile:\s*("(?:[^"\\]|\\.)+")""")
    private val settings = Regex("""\bconfigData\s*:\s*\{([^{}]+)\}""")
    private val field =
        Regex("""\b(vid|aid|domain_id|embed|ref|check_speed)\s*:\s*(\d+|null)(?=\s*(?:,|$))""")
    private val qualityTitles = Regex("""\bquality_titles\s*:\s*\{([^{}]+)\}""")
    private val quality = Regex("""['"]?(lq|hq)['"]?\s*:\s*['"](\d{3,4}p)['"]""")
    private val hex = Regex("[a-fA-F0-9]+")
    private val digits = Regex("[0-9]+")
    private val fluidSource =
        Regex("""\bsetAttribute\(\s*['"]src['"]\s*,\s*("(?:[^"\\]|\\.)+")\s*\)""")
    private val fluidQuality = Regex("""_(\d{3,4}p)\.mp4/?$""")
    private val mediaDefinitions = Regex("""["']?mediaDefinitions["']?\s*:\s*""")

    private val cdnHls = Regex("""\bvar\s+playerConfig\s*=\s*\{\s*sources\s*:\s*""")
    private val xfeedId = Regex("""\bwindow\.VIDEO_ID\s*=\s*(\d+)\b""")
    private val xfeedStream = Regex("""\bwindow\.EMBED_URL\s*=\s*("(?:[^"\\]|\\.)+")""")

    private const val AROUND_ENQUEUE = "window.__reactRouterContext.streamController.enqueue("

    private val milfFoxFiles =
        Regex("""\bvideoFile\s*:\s*("(?:[^"\\]|\\.)+"(?:\s*\+\s*"(?:[^"\\]|\\.)+")*)""")
    private val quotedString = Regex(""""(?:[^"\\]|\\.)+"""")
    private val milfFoxFile = Regex("""\[(\d{3,4}p)]([^,]+)""")

    private data class Config(val url: HttpUrl, val labels: Map<String, String> = emptyMap())

    private fun desktopPlayer(page: Document, address: HttpUrl): Config? {
        val videoId = videoPath.find(address.encodedPath)?.groupValues?.get(1) ?: return null
        for (script in page.select("script")) {
            val js = script.data()
            if (!js.contains("htmlVideoPlayer(") || !js.contains("'/player_config_json/'")) continue
            val data = settings.find(js)?.groupValues?.get(1) ?: continue
            val params = field.findAll(data).associate { it.groupValues[1] to it.groupValues[2] }
            if (params["vid"] != videoId || params.size != PARAMETER_COUNT) continue
            val url =
                address
                    .newBuilder()
                    .encodedPath("/player_config_json/")
                    .query(null)
                    .fragment(null)
                    .apply { params.forEach { (key, value) -> addQueryParameter(key, value) } }
                    .build()
            val labels =
                qualityTitles
                    .find(js)
                    ?.groupValues
                    ?.get(1)
                    ?.let { values ->
                        quality.findAll(values).associate { it.groupValues[1] to it.groupValues[2] }
                    }
                    .orEmpty()
            return Config(url, labels)
        }
        return null
    }

    private fun mobilePlayer(page: Document, address: HttpUrl): Config? {
        val videoId = videoPath.find(address.encodedPath)?.groupValues?.get(1) ?: return null
        val element = page.selectFirst("#video_area video[data-video_id]") ?: return null
        val hash = element.attr("data-video_hash")
        val time = element.attr("data-hash_time")
        if (element.attr("data-video_id") != videoId || !hex.matches(hash) || !digits.matches(time))
            return null
        val url =
            address
                .newBuilder()
                .encodedPath("/player_config")
                .query(null)
                .fragment(null)
                .addQueryParameter("video_hash", hash)
                .addQueryParameter("hash_time", time)
                .addQueryParameter("video_id", videoId)
                .build()
        return Config(url)
    }

    private fun files(config: Config, data: JSONObject): List<Playback.Source> {
        val files = data.optJSONObject("files") ?: return emptyList()
        return listOf("lq", "hq").mapNotNull { key ->
            val raw = files.optString(key).trim()
            if (raw.isEmpty() || raw == "null") return@mapNotNull null
            val url = config.url.resolve(raw) ?: return@mapNotNull null
            if (!url.encodedPath.endsWith(".mp4", true) && !url.encodedPath.endsWith(".m3u8", true))
                return@mapNotNull null
            Playback.Source(url.toString(), config.labels[key])
        }
    }

    private fun fluidSources(page: Document): List<Playback.Source> {
        val player = page.selectFirst(".player-holder:has(video#pll)") ?: return emptyList()
        return player
            .select("script:not([src])")
            .asSequence()
            .map { it.data() }
            .filter {
                it.contains("document.getElementById('pll')") && it.contains("pll.appendChild(")
            }
            .flatMap { fluidSource.findAll(it) }
            .mapNotNull { match ->
                val source =
                    try {
                        JSONTokener(match.groupValues[1]).nextValue() as? String
                    } catch (_: org.json.JSONException) {
                        null
                    }
                val url = source?.toHttpUrlOrNull() ?: return@mapNotNull null
                if (
                    !url.isHttps ||
                        url.host.removePrefix("www.") != "fapnado.com" ||
                        !url.encodedPath.startsWith("/get_file/")
                )
                    return@mapNotNull null
                val label =
                    fluidQuality.find(url.encodedPath)?.groupValues?.get(1)
                        ?: return@mapNotNull null
                Playback.Source(url.toString(), label)
            }
            .distinctBy { it.url }
            .toList()
    }

    private suspend fun ayloSources(
        page: Document,
        address: HttpUrl,
        cdn: String,
    ): List<Playback.Source> {
        val script = page.selectFirst("script#tm_pc_player_setup")?.data() ?: return emptyList()
        val start = mediaDefinitions.find(script)?.range?.last?.plus(1) ?: return emptyList()
        val definitions =
            try {
                JSONTokener(script.substring(start)).nextValue() as? JSONArray
            } catch (_: org.json.JSONException) {
                null
            } ?: return emptyList()
        for ((format, suffix) in listOf("mp4" to ".mp4", "hls" to ".m3u8")) {
            val endpoint =
                (0 until definitions.length()).firstNotNullOfOrNull { index ->
                    val item = definitions.optJSONObject(index) ?: return@firstNotNullOfOrNull null
                    address.resolve(item.optString("videoUrl"))?.takeIf {
                        item.optString("format") == format &&
                            it.isHttps &&
                            it.host == address.host &&
                            it.encodedPath.trimEnd('/') == "/media/$format"
                    }
                } ?: continue
            val files =
                RequestLimits.optional(PLAYER_TIMEOUT_MS) {
                    val response =
                        Network.page(
                            PageRequest(
                                endpoint.toString(),
                                headers = mapOf("Accept" to "application/json"),
                            ),
                            page.baseUri(),
                        )
                    JSONArray(response.wholeText())
                } ?: continue
            val sources =
                (0 until files.length())
                    .mapNotNull { index ->
                        val file = files.optJSONObject(index) ?: return@mapNotNull null
                        val height =
                            file.optString("quality").toIntOrNull() ?: return@mapNotNull null
                        val url =
                            file.optString("videoUrl").toHttpUrlOrNull() ?: return@mapNotNull null
                        if (
                            height !in 1..QualityLinks.MAX_HEIGHT ||
                                !url.isHttps ||
                                !url.host.endsWith(cdn) ||
                                !url.encodedPath.endsWith(suffix, true)
                        )
                            return@mapNotNull null
                        Playback.Source(url.toString(), "${height}p")
                    }
                    .distinctBy { it.url }
            if (sources.isNotEmpty()) return sources
        }
        return emptyList()
    }

    private fun cdnPlayerSources(page: Document, publisher: String): List<Playback.Source> {
        for (script in page.select("script:not([src])")) {
            val text = script.data()
            val start = cdnHls.find(text)?.range?.last?.plus(1) ?: continue
            val config =
                try {
                    JSONTokener(text.substring(start)).nextValue() as? JSONObject
                } catch (_: org.json.JSONException) {
                    null
                } ?: continue
            val url = config.optString("hlsAuto").toHttpUrlOrNull() ?: continue
            if (
                url.isHttps && url.host == "cdn.$publisher" && url.encodedPath.endsWith("_TPL_.mp4")
            ) {
                return listOf(Playback.Source(url.toString()))
            }
        }
        return emptyList()
    }

    private fun xfeedSources(page: Document): List<Playback.Source> {
        for (script in page.select("script:not([src])")) {
            val text = script.data()
            val id = xfeedId.find(text)?.groupValues?.get(1) ?: continue
            val literal = xfeedStream.find(text)?.groupValues?.get(1) ?: continue
            val raw =
                try {
                    JSONTokener(literal).nextValue() as? String
                } catch (_: org.json.JSONException) {
                    null
                }
            val url = raw?.toHttpUrlOrNull() ?: continue
            if (
                url.isHttps &&
                    url.host.startsWith("vxf") &&
                    url.host.endsWith(".cachefly.net") &&
                    url.encodedPath.startsWith("/hls/") &&
                    url.encodedPath.endsWith("/$id/main.m3u8")
            ) {
                return listOf(Playback.Source(url.toString()))
            }
        }
        return emptyList()
    }

    private fun aroundSources(page: Document): List<Playback.Source> {
        val values =
            page
                .select("script:not([src])")
                .asSequence()
                .mapNotNull { script ->
                    val text = script.data()
                    val start = text.indexOf(AROUND_ENQUEUE)
                    if (start < 0) return@mapNotNull null
                    try {
                        val message =
                            JSONTokener(text.substring(start + AROUND_ENQUEUE.length)).nextValue()
                                as? String ?: return@mapNotNull null
                        if (message.startsWith("[")) JSONArray(message) else null
                    } catch (_: org.json.JSONException) {
                        null
                    }
                }
                .firstOrNull() ?: return emptyList()

        fun field(parent: JSONObject, name: String): Any? {
            val key =
                parent.keys().asSequence().firstOrNull {
                    val index = it.removePrefix("_").toIntOrNull() ?: return@firstOrNull false
                    it.startsWith("_") && values.optString(index) == name
                } ?: return null
            return values.opt(parent.optInt(key, -1))
        }

        val root = values.optJSONObject(0) ?: return emptyList()
        val loaders = field(root, "loaderData") as? JSONObject ?: return emptyList()
        val route = field(loaders, "geoip-single-video") as? JSONObject ?: return emptyList()
        val detail = field(route, "videoData") as? JSONObject ?: return emptyList()
        val video = field(detail, "video") as? JSONObject ?: return emptyList()
        val files = field(video, "files") as? JSONArray ?: return emptyList()
        return (0 until files.length())
            .mapNotNull { index ->
                val file = values.optJSONObject(files.optInt(index, -1)) ?: return@mapNotNull null
                val url =
                    (field(file, "url") as? String)?.toHttpUrlOrNull() ?: return@mapNotNull null
                if (
                    url.isHttps &&
                        url.host == "kvs.around.xxx" &&
                        url.encodedPath.startsWith("/get_file/")
                ) {
                    Playback.Source(url.toString())
                } else null
            }
            .distinctBy { it.url }
    }

    /** A catalogue mirror can declare the same video on its original publishing domain. */
    internal fun playbackReferer(page: Document): String {
        val address = page.baseUri().toHttpUrlOrNull() ?: return page.baseUri()
        val publisher = canonicalAbHosts[address.host.removePrefix("www.")] ?: return page.baseUri()
        val id =
            playerVideoPath.find(address.encodedPath)?.groupValues?.get(1) ?: return page.baseUri()
        val canonical =
            page.selectFirst("link[rel=canonical][href]")?.absUrl("href")?.toHttpUrlOrNull()
                ?: return page.baseUri()
        return canonical
            .takeIf {
                it.isHttps &&
                    it.host.removePrefix("www.") == publisher &&
                    playerVideoPath.find(it.encodedPath)?.groupValues?.get(1) == id
            }
            ?.toString() ?: page.baseUri()
    }

    private suspend fun abSources(
        page: Document,
        address: HttpUrl,
        referer: String,
    ): List<Playback.Source> {
        val id =
            playerVideoPath.find(address.encodedPath)?.groupValues?.get(1)
                ?: page.select("script:not([src])").asSequence().firstNotNullOfOrNull { script ->
                    val js = script.data()
                    val start =
                        pageConstants.find(js)?.range?.last?.plus(1)
                            ?: return@firstNotNullOfOrNull null
                    val constants =
                        try {
                            JSONTokener(js.substring(start)).nextValue() as? JSONObject
                        } catch (_: org.json.JSONException) {
                            null
                        }
                    constants
                        ?.optJSONObject("query")
                        ?.optString("video_id")
                        ?.takeIf(digits::matches)
                }
                ?: return emptyList()
        val target = referer.toHttpUrlOrNull()?.takeIf(HttpUrl::isHttps) ?: return emptyList()
        return EmbeddedPlayers.abFiles("https://${target.host}", id, referer)
    }

    private fun gallerySources(page: Document, host: String): List<Playback.Source> {
        val player =
            page.selectFirst("astro-island[component-url*=/GalleryPlayer.][props]")
                ?: return emptyList()
        val props =
            try {
                JSONObject(player.attr("props"))
            } catch (_: org.json.JSONException) {
                return emptyList()
            }
        val gallery = props.optJSONArray("gallery")?.optJSONObject(1) ?: return emptyList()
        val urls = gallery.optJSONArray("urls")?.optJSONObject(1) ?: return emptyList()
        val files = urls.optJSONArray("mp4")?.optJSONArray(1) ?: return emptyList()
        return (0 until files.length())
            .mapNotNull { index ->
                val url =
                    files.optJSONArray(index)?.optString(1)?.toHttpUrlOrNull()
                        ?: return@mapNotNull null
                if (
                    !url.isHttps ||
                        !url.host.endsWith(".$host") ||
                        !url.encodedPath.endsWith(".mp4")
                )
                    return@mapNotNull null
                Playback.Source(url.toString())
            }
            .distinctBy { it.url }
    }

    private fun defineBabeSources(page: Document, address: HttpUrl): List<Playback.Source> {
        val files =
            page.select("script:not([src])").asSequence().firstNotNullOfOrNull { script ->
                val literal =
                    defineBabeFiles.find(script.data())?.groupValues?.get(1)
                        ?: return@firstNotNullOfOrNull null
                try {
                    JSONTokener(literal).nextValue() as? String
                } catch (_: org.json.JSONException) {
                    null
                }
            } ?: return emptyList()
        return labeledRedirects(files, address)
    }

    private fun milfFoxSources(page: Document, address: HttpUrl): List<Playback.Source> {
        val fields =
            page
                .select("script:not([src])")
                .asSequence()
                .map { it.data() }
                .filter { it.contains("var MFConfig=") }
                .mapNotNull { milfFoxFiles.find(it)?.groupValues?.get(1) }
                .firstOrNull() ?: return emptyList()
        val files =
            try {
                quotedString.findAll(fields).joinToString("") {
                    JSONTokener(it.value).nextValue() as? String ?: ""
                }
            } catch (_: org.json.JSONException) {
                return emptyList()
            }
        return labeledRedirects(files, address)
    }

    private fun labeledRedirects(files: String, address: HttpUrl): List<Playback.Source> =
        milfFoxFile
            .findAll(files)
            .mapNotNull { match ->
                val label = match.groupValues[1]
                val url = address.resolve(match.groupValues[2]) ?: return@mapNotNull null
                if (
                    url.isHttps &&
                        url.host == address.host &&
                        url.encodedPath == "/player/get_video.php" &&
                        url.queryParameter("q") == label
                ) {
                    Playback.Source(url.toString(), label)
                } else null
            }
            .distinctBy { it.url }
            .toList()

    suspend fun sources(page: Document, referer: String = page.baseUri()): List<Playback.Source> {
        val address = page.baseUri().toHttpUrlOrNull() ?: return emptyList()
        val host = address.host.removePrefix("www.")
        return when (host) {
            in abPlayerHosts -> abSources(page, address, referer)
            in ayloCdn -> ayloSources(page, address, ayloCdn.getValue(host))
            in galleryPlayerHosts -> gallerySources(page, host)
            "drtuber.com",
            "nuvid.com" -> request(desktopPlayer(page, address), page.baseUri())
            "m.drtuber.com",
            "m.nuvid.com",
            "viptube.com",
            "m.viptube.com" -> mobileSources(page, address)
            "eporner.com" -> EPornerPlayer.sources(page)
            "rainblow.xxx",
            "thepornstar.com",
            "faptor.com",
            "trashreality.com",
            "fapnow.xxx",
            "lesbianbliss.com" -> fluidSources(page)
            "fetishpapa.com",
            "pornoxo.com" -> cdnPlayerSources(page, address.host.removePrefix("www."))
            "xfeed.com" -> xfeedSources(page)
            "around.xxx" -> aroundSources(page)
            "milffox.com" -> milfFoxSources(page, address)
            "definebabe.com" -> defineBabeSources(page, address)
            else -> emptyList()
        }
    }

    fun requiresPaidAccess(page: Document): Boolean {
        val host = page.baseUri().toHttpUrlOrNull()?.host?.removePrefix("www.")
        if (host != "faphouse.com" && host?.endsWith(".faphouse.com") != true) return false
        val current =
            page.selectFirst("script#view-state-data[type=application/json]")?.data()
                ?: return false
        val video =
            try {
                JSONObject(current).optJSONObject("video")
            } catch (_: org.json.JSONException) {
                null
            }
        return video?.opt("videoViewAllowed") == false &&
            video.optString("videoAccessType") in setOf("premium", "paid", "fan")
    }

    private suspend fun mobileSources(page: Document, address: HttpUrl): List<Playback.Source> {
        val config = mobilePlayer(page, address) ?: return emptyList()
        val found = request(config, page.baseUri())
        if (found.isNotEmpty()) return found
        // A cached page can carry an expired hash. Refresh once with the player's current data.
        val refreshed =
            RequestLimits.optional(PLAYER_TIMEOUT_MS) {
                Network.page(
                    PageRequest(page.baseUri(), headers = mapOf("Cache-Control" to "no-cache")),
                    page.baseUri(),
                )
            } ?: return emptyList()
        val updated = mobilePlayer(refreshed, address)
        return if (updated == config) emptyList() else request(updated, refreshed.baseUri())
    }

    private suspend fun request(config: Config?, referrer: String): List<Playback.Source> {
        if (config == null) return emptyList()
        return RequestLimits.optional(STREAM_TIMEOUT_MS) {
                app.get(
                        config.url.toString(),
                        headers =
                            Network.headers(referrer) +
                                mapOf(
                                    "Accept" to "application/json, text/javascript, */*; q=0.01",
                                    "Content-Type" to
                                        "application/x-www-form-urlencoded; charset=utf-8",
                                    "X-Requested-With" to "XMLHttpRequest",
                                ),
                    )
                    .okhttpResponse
                    .use { response ->
                        if (!response.isSuccessful) return@use emptyList()
                        val text = response.body?.string() ?: return@use emptyList()
                        files(config, JSONObject(text))
                    }
            }
            .orEmpty()
    }
}

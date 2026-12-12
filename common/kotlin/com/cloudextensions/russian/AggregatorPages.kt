package com.cloudextensions.russian

import java.net.URI
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.nodes.Document

private const val PREVIEW_SEGMENTS = 5
private const val ID_INDEX = 3
private const val FILENAME_INDEX = 4

/** Fields explicitly attached to the current video, never unrelated JSON feed entries. */
object AggregatorPages {
    fun video(page: Document): JSONObject? = AggregatorVideo.video(page)

    private fun labels(value: Any?): List<String> =
        when (value) {
            is JSONArray -> (0 until value.length()).flatMap { labels(value.opt(it)) }
            is JSONObject -> labels(value.optString("name").ifBlank { value.optString("label") })
            is String -> value.split(',').mapNotNull(Metadata::tag)
            else -> emptyList()
        }

    private fun tags(item: JSONObject): List<String> =
        (labels(item.opt("tags")) + labels(item.opt("categories"))).distinctBy { it.lowercase() }

    private fun pageTags(page: Document, state: JSONObject?): List<String> {
        val address = URI(page.baseUri()).host.orEmpty().removePrefix("www.")
        val host = if (address.endsWith(".faphouse.com")) "faphouse.com" else address
        val selector =
            when (host) {
                "m.drtuber.com",
                "drtuber.com" ->
                    ".watch .tools_cat a[href*=/tags/], .watch .tools_cat a[href*=/categories/], " +
                        ".video_box .categories_list a[href*=/tags/], .video_box .categories_list a[href*=/" +
                        "categories/]"
                "m.viptube.com",
                "viptube.com" -> ".data_name .list a.selected"
                "faphouse.com" -> ".video-info-details__categories a[href^=/c/]"
                "pornezy.com",
                "fapvana.com",
                "pornvio.com",
                "bondagenest.com",
                "sexpester.com",
                "matur3.com",
                "w4nkr.com",
                "extremehoes.com",
                "threesomerz.com" ->
                    ".vp-i .taxl a[href^=/tag/], .vp-i .taxl a[href^=/tags/], .vp-i .taxl a.tx-c"
                "yesvids.com" -> ".chips-row a[href^=/categories/]"
                "reflectivedesire.com" ->
                    ".video-tags .video-tags-list a, .video-tags-line .video-tags-links a"
                "fapcat.com" ->
                    ".block-details .item a[href*=/tags/], .block-details .item a[href*=/categories/]"
                "vrporn.com" -> ".list.mt2-6 a[href^=/tag/]"
                "lujuriax.com" -> ".xv-tags-box a"
                "anal.media" -> "#extras a[rel=tag]"
                "youporn.com" ->
                    ":is(#watch-container, .watch-container) .videoTags a.tm_carousel_tag:is([href^=/" +
                        "category/], [href^=/porntags/])"
                else ->
                    ".VideoDetailArea .VideoQuickLinks a[href*=/category/], .VideoDetailArea " +
                        ".VideoQuickLinks a[href*=/tag/]"
            }
        val visible = page.select(selector).mapNotNull { Metadata.tag(it.text()) }
        if (!EmbeddedPlayers.isXHamsterHost(host))
            return visible +
                page
                    .select(
                        "meta[property=video:tag], meta[name=video:tag], meta[property=og:video:tag]"
                    )
                    .flatMap { labels(it.attr("content")) }

        if (state == null) return visible
        val component = state.optJSONObject("videoTagsComponent") ?: return visible
        val id = state.optJSONObject("videoEntity")?.optString("id").orEmpty()
        if (id.isBlank() || component.optString("videoId") != id) return visible
        val items = component.optJSONArray("tags") ?: return visible
        return (0 until items.length()).mapNotNull { index ->
            val item = items.optJSONObject(index) ?: return@mapNotNull null
            if (!item.optBoolean("isTag") && !item.optBoolean("isCategory")) return@mapNotNull null
            Metadata.tag(item.optString("name"))
        }
    }

    private val analdinVideoPath = Regex("""^/videos/(\d+)(?:/.*)?$""")
    private val analdinPreview = Regex("""\bpreview_url\s*:\s*['"]([^'"]+)['"]""")

    internal fun analdinCover(video: String, image: String?): String? {
        val address = video.toHttpUrlOrNull() ?: return null
        if (address.host.removePrefix("www.") != "analdin.xxx") return null
        val id =
            analdinVideoPath.matchEntire(address.encodedPath)?.groupValues?.get(1) ?: return null
        val poster = image?.toHttpUrlOrNull() ?: return null
        val parts = poster.pathSegments
        return image.takeIf {
            poster.isHttps &&
                poster.host == "i.analdin.com" &&
                parts.size == PREVIEW_SEGMENTS &&
                parts.take(2) == listOf("contents", "videos_screenshots") &&
                parts[ID_INDEX] == id &&
                parts[FILENAME_INDEX] == "preview.jpg"
        }
    }

    fun detail(page: Document, spec: SiteSpec): VideoDetail {
        val address = URI(page.baseUri())
        val mobileDrTuber = address.host == "m.drtuber.com"
        val analdin =
            address.host?.removePrefix("www.") == "analdin.xxx" &&
                address.path.orEmpty().matches(Regex("""^/videos/\d+(?:/.*)?$"""))
        val titleSelector =
            when {
                mobileDrTuber ->
                    ".video_play > .container > .thumbs_result:not(#footer-lc) .heading h2"
                analdin -> "head > title"
                else -> spec.detailTitleSelector
            }
        val listing =
            if (analdin)
                spec.copy(
                    tagSelector =
                        ".block-details .item a[href*=/categories/], .block-details .item a[href*=/tags/]"
                )
            else spec
        val base =
            Metadata.detail(
                    page,
                    listing.copy(
                        descriptionSelector = ".VideoDescription, .video-desc, .vp-description",
                        detailTitleSelector = titleSelector,
                    ),
                )
                .let { detail ->
                    if (analdin) {
                        val poster =
                            page.select("script").firstNotNullOfOrNull { script ->
                                analdinPreview.findAll(script.data()).firstNotNullOfOrNull {
                                    analdinCover(page.baseUri(), it.groupValues[1])
                                }
                            }
                        detail.copy(
                            title =
                                detail.title.replace(Regex("""(?i)\s*/\s*Analdin\.com\s*$"""), ""),
                            poster = poster ?: detail.poster,
                        )
                    } else detail
                }
        val item = video(page)
        val state =
            if (EmbeddedPlayers.isXHamsterHost(address.host.orEmpty().removePrefix("www.")))
                EmbeddedPlayers.initials(page)
            else null
        val tags =
            (item?.let(::tags).orEmpty() + pageTags(page, state) + base.tags.flatMap(::labels))
                .distinctBy { it.lowercase() }
        if (item == null) {
            val xHamsterVideo =
                state?.optJSONObject("videoEntity")?.takeIf { entity ->
                    val hash = entity.optString("idHashSlug")
                    hash.isNotBlank() && address.path.orEmpty().trimEnd('/').endsWith("-$hash")
                }
            return base.copy(
                tags = tags,
                duration =
                    Metadata.timing(xHamsterVideo?.optString("duration")).ifBlank { base.duration },
                description =
                    base.description.ifBlank {
                        Metadata.description(xHamsterVideo?.optString("description"), base.title)
                    },
            )
        }
        val meta = item.optJSONObject("metadata")
        val duration =
            Metadata.timing(meta?.optString("duration")).ifBlank {
                Metadata.timing(item.optString("duration"))
            }
        return base.copy(
            title =
                base.title.ifBlank {
                    Metadata.title(
                        page.baseUri(),
                        listOf(meta?.optString("title").orEmpty(), item.optString("title")),
                        language = spec.titleLanguage,
                        fromDetail = true,
                    )
                },
            tags = tags,
            duration = duration.ifBlank { base.duration },
            description = Metadata.description(item.optString("description"), base.title),
            poster = Metadata.choosePoster(page.baseUri(), base.poster, item.optString("poster")),
        )
    }

    fun related(page: Document, spec: SiteSpec): List<VideoCard> {
        val host = URI(page.baseUri()).host
        val data =
            AggregatorVideo.props(page)?.optJSONObject("initialRelatedVideos")?.optJSONArray("data")
        val result = mutableListOf<VideoCard>()
        if (video(page) != null && data != null)
            for (i in 0 until data.length()) {
                val item = data.optJSONObject(i) ?: continue
                val url = absolute(page.baseUri(), item.optString("basePath")) ?: continue
                val meta = item.optJSONObject("metadata")
                val title = meta?.optString("title").orEmpty().ifBlank { item.optString("title") }
                if (!Metadata.sourceValue(title)) continue
                val labels = tags(item)
                if (!ContentPolicy.accepts(title, labels)) continue
                val poster =
                    item.optJSONObject("thumbnails")?.optString("md").orEmpty().ifBlank {
                        item.optString("poster")
                    }
                result +=
                    VideoCard(
                        Metadata.title(url, listOf(title)),
                        url,
                        Metadata.rememberPoster(url, poster),
                        Metadata.timing(meta?.optString("duration")),
                        labels,
                    )
            }
        if (result.isEmpty() && host.orEmpty().removePrefix("www.") == "youporn.com") {
            result +=
                Metadata.cards(
                    page,
                    spec.copy(
                        cards =
                            ":is(#relatedVideosWrapper, #relatedVideos) article.video-box:has(img)",
                        link = "a.video-title-text[href^=/watch/]",
                        titleSelector = "a.video-title-text",
                    ),
                )
        }
        if (result.isEmpty()) {
            when (host?.removePrefix("www.")) {
                "anal.media" -> result += analMediaRelated(page, spec)
                "xv-ru.com",
                "xvideos.com" -> result += xVideosRelated(page, spec)
            }
        }
        if (result.isEmpty()) {
            val selectors =
                listOf(
                        ".RelatedVideos a[href*=/video/]:has(img)",
                        "main article.card a[href*=/video/]:has(img)",
                        "#list_videos_related_videos_items a[href*=/videos/]:has(img)",
                        "#list_videos_related_videos_items a[href*=/video/]:has(img)",
                        "#relateddiv a[href*=/video-]:has(img)",
                        ".video_play > .thumbs_result a[href*=/video/]:has(img)",
                    )
                    .joinToString(",")
            result +=
                Metadata.cards(
                    page,
                    spec.copy(
                        cards = selectors,
                        link = "a[href]",
                        titleSelector = ".card-t,.title,h2,h3",
                    ),
                )
        }
        return result
            .filter { videoKey(it.url) != videoKey(page.baseUri()) && URI(it.url).host == host }
            .distinctBy { videoKey(it.url) }
    }

    private val backgroundImage =
        Regex("""(?i)\bbackground(?:-image)?\s*:\s*url\(\s*['"]?([^'"\s)]+)""")
    private val xVideosRelatedAssignment = Regex("""\bvar\s+video_related\s*=\s*""")

    private fun analMediaRelated(page: Document, spec: SiteSpec): List<VideoCard> =
        page.select(":is(#singlePostSimilarVids, #relatedPostsWrap) .item.clip").mapNotNull { tile
            ->
            val link = tile.selectFirst("a.clip-link[href]") ?: return@mapNotNull null
            val url = link.absUrl("href").toHttpUrlOrNull() ?: return@mapNotNull null
            if (url.host != "anal.media" || !url.isHttps) return@mapNotNull null
            val title =
                Metadata.title(
                    url.toString(),
                    listOf(link.attr("title"), link.text()),
                    language = spec.titleLanguage,
                )
            if (title.isBlank() || !ContentPolicy.accepts(title, source = spec.id))
                return@mapNotNull null
            val image =
                tile
                    .selectFirst(".thumb[style]")
                    ?.attr("style")
                    ?.let(backgroundImage::find)
                    ?.groupValues
                    ?.get(1)
            VideoCard(
                title,
                url.toString(),
                Metadata.rememberPoster(url.toString(), image),
                "",
                emptyList(),
            )
        }

    private fun xVideosRelated(page: Document, spec: SiteSpec): List<VideoCard> {
        val base = page.baseUri().toHttpUrlOrNull() ?: return emptyList()
        val feed =
            page.select("script").firstNotNullOfOrNull { script ->
                val text = script.data()
                val marker = xVideosRelatedAssignment.find(text) ?: return@firstNotNullOfOrNull null
                runCatching {
                        JSONTokener(text.substring(marker.range.last + 1)).nextValue() as? JSONArray
                    }
                    .getOrNull()
            } ?: return emptyList()
        return (0 until feed.length()).mapNotNull { index ->
            val item = feed.optJSONObject(index) ?: return@mapNotNull null
            val url = base.resolve(item.optString("u")) ?: return@mapNotNull null
            if (
                url.host != base.host ||
                    !url.isHttps ||
                    !Regex("^/video(?:\\.|[0-9])").containsMatchIn(url.encodedPath)
            )
                return@mapNotNull null
            val title =
                Metadata.title(
                    url.toString(),
                    listOf(item.optString("tf"), item.optString("t")),
                    language = spec.titleLanguage,
                )
            if (title.isBlank() || !ContentPolicy.accepts(title, source = spec.id))
                return@mapNotNull null
            val poster = Metadata.rememberPoster(url.toString(), item.optString("i"))
            VideoCard(
                title,
                url.toString(),
                poster,
                Metadata.timing(item.optString("d")),
                emptyList(),
            )
        }
    }
}

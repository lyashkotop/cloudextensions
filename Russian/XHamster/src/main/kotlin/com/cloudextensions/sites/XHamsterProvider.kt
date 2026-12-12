package com.cloudextensions.sites

import com.cloudextensions.russian.AggregatorPages
import com.cloudextensions.russian.ContentPolicy
import com.cloudextensions.russian.EmbeddedPlayers
import com.cloudextensions.russian.HttpStatus
import com.cloudextensions.russian.Metadata
import com.cloudextensions.russian.Network
import com.cloudextensions.russian.PageRequest
import com.cloudextensions.russian.Playback
import com.cloudextensions.russian.RussianProvider
import com.cloudextensions.russian.SearchListingEvidence
import com.cloudextensions.russian.Section
import com.cloudextensions.russian.SiteSpec
import com.cloudextensions.russian.VideoDetail
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

private const val RELATED_TIMEOUT_MS = 2_600L
private const val MAX_PATH_SEGMENTS = 3
private const val PAGE_SIZE = 40

class XHamsterProvider :
    RussianProvider(
        SiteSpec(
            id = "XHamster",
            title = "1. xHamster",
            origin = "https://ru.xhamster.com",
            cards = ".video-thumb[data-video-type=video]:has(a.video-thumb__image-container[href])",
            link = "a.video-thumb__image-container[href]",
            titleSelector = ".video-thumb-info__name",
            detailTitleSelector = "main h1, h1",
            durationSelector = "[itemprop=duration]",
            titleLanguage = "ru",
            related = ".thumb-list--related",
            searchContainer = "#cloudextensions-video-results",
            sections = listOf(Section("Популярное", "/best"), Section("Новинки", "/newest")),
        )
    ) {
    override val requiresListingReview = true
    override val relatedBudgetMillis = RELATED_TIMEOUT_MS

    override fun relatedCategoryUrls(document: Document): List<String> {
        val state = EmbeddedPlayers.initials(document) ?: return emptyList()
        val videoId = state.optJSONObject("videoEntity")?.optString("id").orEmpty()
        val component = state.optJSONObject("videoTagsComponent") ?: return emptyList()
        if (videoId.isBlank() || component.optString("videoId") != videoId) return emptyList()
        val tags = component.optJSONArray("tags") ?: return emptyList()
        return (0 until tags.length()).mapNotNull { index ->
            val tag = tags.optJSONObject(index) ?: return@mapNotNull null
            val url = tag.optString("url").toHttpUrlOrNull() ?: return@mapNotNull null
            url.toString().takeIf {
                tag.optBoolean("isCategory") &&
                    url.encodedPath.startsWith("/categories/") &&
                    ContentPolicy.accepts(tag.optString("name"), source = spec.id)
            }
        }
    }

    private val catalogueAgent =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    override suspend fun searchRequest(term: String): PageRequest =
        PageRequest(
            mainUrl
                .toHttpUrl()
                .newBuilder()
                .encodedPath("/search/")
                .addPathSegment(term.lowercase(Locale.ROOT).replace(' ', '+'))
                .build()
                .toString()
        )

    override suspend fun page(request: PageRequest): Document {
        val requested = request.url.toHttpUrlOrNull()
        val section = requested?.pathSegments?.firstOrNull()
        val headers = request.headers + ("Accept-Language" to Network.RUSSIAN_LANGUAGE)
        val catalogueHeaders =
            if (
                section in setOf("best", "newest", "search", "videos") &&
                    headers.keys.none { it.equals("User-Agent", ignoreCase = true) }
            ) {
                headers + ("User-Agent" to catalogueAgent)
            } else headers
        val original = super.page(request.copy(headers = catalogueHeaders))
        if (
            section == "categories" &&
                requested.pathSegments.size in 2..MAX_PATH_SEGMENTS &&
                requested.pathSegments[1].isNotBlank()
        ) {
            return categoryPage(requested, original)
        }
        if (section != "search") return original
        val result = Document.createShell(request.url)
        result.attr("data-response-code", original.attr("data-response-code"))
        val address = original.baseUri().toHttpUrlOrNull() ?: return result
        if (
            Metadata.emptySearch(original, request) ||
                !SearchListingEvidence.xHamsterSearchRoute(requested, address)
        )
            return result
        val state = EmbeddedPlayers.initials(original) ?: return result
        val term = requested.pathSegments.last(String::isNotBlank)
        val items =
            SearchListingEvidence.xHamsterResults(state, term, original.attr("data-response-code"))
                ?: return result
        result.setBaseUri(original.baseUri())
        val listing =
            result.body().appendElement("section").attr("id", "cloudextensions-video-results")
        appendListingCards(listing, items, address)
        val pagination = state.optJSONObject("pagination")
        val nextPage = pagination?.optInt("next") ?: 0
        val template = pagination?.optString("pageLinkTemplate").orEmpty()
        val nextUrl = template.replace("{#}", nextPage.toString()).toHttpUrlOrNull()
        val lastPage = pagination?.optInt("maxPages") ?: 0
        if (
            nextPage in ((pagination?.optInt("active") ?: 0) + 1)..lastPage &&
                nextUrl != null &&
                nextUrl.host == address.host &&
                nextUrl.encodedPath == address.encodedPath
        )
            listing.appendElement("a").attr("rel", "next").attr("href", nextUrl.toString())
        return result
    }

    private fun categoryPage(requested: okhttp3.HttpUrl, original: Document): Document {
        val address = original.baseUri().toHttpUrlOrNull()
        val result = Document.createShell(requested.toString())
        val status = original.attr("data-response-code")
        result.attr("data-response-code", status)
        if (
            address == null ||
                address.host != requested.host ||
                address.encodedPath.trimEnd('/') != requested.encodedPath.trimEnd('/') ||
                status.toIntOrNull() !in HttpStatus.OK..HttpStatus.SUCCESS_END
        )
            return result
        if (original.selectFirst(spec.cards) != null) return original

        val slug = requested.pathSegments[1]
        val state = EmbeddedPlayers.initials(original) ?: return result
        val items = SearchListingEvidence.xHamsterCategoryResults(state, slug) ?: return result
        val listing = result.body().appendElement("section")
        appendListingCards(listing, items, address)
        val number = requested.pathSegments.getOrNull(2)?.toIntOrNull() ?: 1
        if (items.length() >= PAGE_SIZE && number in 1 until Int.MAX_VALUE) {
            val next =
                address
                    .newBuilder()
                    .encodedPath("/categories/")
                    .addPathSegment(slug)
                    .addPathSegment((number + 1).toString())
                    .build()
            listing.appendElement("a").attr("rel", "next").attr("href", next.toString())
        }
        return result
    }

    private fun appendListingCards(listing: Element, items: JSONArray, address: okhttp3.HttpUrl) {
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            if (item.optString("videoType") != "video") continue
            val url = address.resolve(item.optString("pageURL")) ?: continue
            if (
                url.host !in setOf("ru.xhamster.com", "xhamster.com") ||
                    !url.encodedPath.startsWith("/videos/")
            )
                continue
            val title = item.optString("title").takeIf(Metadata::sourceValue) ?: continue
            val card =
                listing
                    .appendElement("article")
                    .addClass("video-thumb")
                    .attr("data-video-type", "video")
            val link =
                card
                    .appendElement("a")
                    .addClass("video-thumb__image-container")
                    .attr("href", url.toString())
                    .attr("title", title)
            link
                .appendElement("img")
                .attr("src", item.optString("imageURL").ifBlank { item.optString("thumbURL") })
                .attr("alt", title)
            card.appendElement("span").attr("data-duration", item.optString("duration"))
        }
    }

    private val descriptionBoundary = Regex("""(?<=[.!?])\s+|[\r\n]+""")
    private val advertising =
        Regex(
            """(?iu)\b(?:https?://|www\.|xhamster\.[a-z]+|xhamsterlive|onlyfans\.com|мой телеграм|""" +
                """ссылка в профиле|link in (?:my )?(?:bio|profile)|follow me (?:on|at)|подпишись|""" +
                """подписывайтесь|промокод)"""
        )

    override fun readMetadata(document: Document): VideoDetail {
        val metadata = AggregatorPages.detail(document, spec)
        val description =
            metadata.description
                .split(descriptionBoundary)
                .filterNot(advertising::containsMatchIn)
                .joinToString(" ")
                .trim()
        val detail = metadata.copy(description = description)
        val address = document.baseUri().toHttpUrlOrNull() ?: return detail
        val video =
            EmbeddedPlayers.initials(document)?.optJSONObject("videoEntity") ?: return detail
        val identity = video.optString("idHashSlug").takeIf(String::isNotBlank) ?: return detail
        val slug = address.pathSegments.lastOrNull(String::isNotBlank).orEmpty()
        if (slug != identity && !slug.endsWith("-$identity")) return detail
        val title =
            Metadata.title(
                document.baseUri(),
                listOf(video.optString("title"), detail.title),
                "ru",
                fromDetail = true,
            )
        return detail.copy(title = title.ifBlank { detail.title })
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val document = page(PageRequest(data, headers = mapOf("User-Agent" to Network.USER_AGENT)))
        return Playback.linksFromPage(
            name,
            mainUrl,
            data,
            document,
            emptyList(),
            subtitleCallback,
            callback,
        )
    }
}

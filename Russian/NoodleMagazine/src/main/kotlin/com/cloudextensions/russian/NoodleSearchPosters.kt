package com.cloudextensions.russian

import com.lagradost.NoodleMagazineProvider
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.newSearchResponseList
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document

private const val SEARCH_COVER_SLOTS = 3
private const val REPAIR_TIMEOUT_MS = 3300L
private const val VERIFY_TIMEOUT_MS = 1000L
private const val DETAIL_TIMEOUT_MS = 1700L
private const val MAX_CANDIDATES = 5

internal class NoodleSearchPosters(private val provider: NoodleMagazineProvider) :
    ReliableProvider(provider, "NoodleMagazine") {
    private val requests = Semaphore(SEARCH_COVER_SLOTS)

    override suspend fun search(query: String, page: Int): SearchResponseList = coroutineScope {
        val result = super.search(query, page)
        val cards =
            result.items
                .take(SEARCH_COVER_SLOTS)
                .map { item ->
                    async {
                        if (item !is MovieSearchResponse) item
                        else
                            RequestLimits.optional(REPAIR_TIMEOUT_MS) {
                                requests.withPermit { repair(item) }
                            } ?: item
                    }
                }
                .awaitAll()
        newSearchResponseList(cards + result.items.drop(SEARCH_COVER_SLOTS), result.hasNext)
    }

    private suspend fun repair(card: MovieSearchResponse): MovieSearchResponse {
        val video = VideoCard(card.name, card.url, card.posterUrl)
        val covers = provider.homePosters
        covers.cached(video)?.let {
            return card.copy(posterUrl = it, posterHeaders = emptyMap())
        }
        val existing = card.posterUrl
        val headers = card.posterHeaders.orEmpty()
        val tried = mutableSetOf<String>()

        suspend fun confirmed(image: String): MovieSearchResponse? {
            if (!tried.add(image)) return null
            val imageHeaders = Network.replacementImageHeaders(image, card.url, headers)
            if (!covers.verify(video, image, imageHeaders, VERIFY_TIMEOUT_MS)) return null
            val local = covers.cached(video)
            return card.copy(
                posterUrl = local ?: image,
                posterHeaders = if (local != null) emptyMap() else imageHeaders,
            )
        }

        if (existing != null) {
            directImage(existing)
                ?.let { confirmed(it) }
                ?.let {
                    return it
                }
            if (existing.toHttpUrlOrNull()?.host != "img.pvvstream.pro") {
                confirmed(existing)?.let {
                    return it
                }
            }
        }

        val page =
            RequestLimits.optional(DETAIL_TIMEOUT_MS) { provider.posterPage(card.url) }
                ?: return card
        if (NoodleCatalogue.identity(page.baseUri()) != NoodleCatalogue.identity(card.url))
            return card
        val sources =
            publishedImages(page)
                .flatMap { listOfNotNull(directImage(it), it) }
                .distinct()
                .take(MAX_CANDIDATES)
        return sources.firstNotNullOfOrNull { confirmed(it) } ?: card
    }

    companion object {
        private val wrappedPreview =
            Regex(
                """^/preview/[^/]+/[^/]+/[0-9]+/(sun[0-9]+(?:-[0-9]+)?\.vkuserphoto\.ru|i\.mycdn\.me|""" +
                    """iv\.okcdn\.ru)(/[^/].*)$"""
            )

        fun publishedImages(page: Document): List<String> {
            val structured = Metadata.ownVideo(page)?.opt("thumbnailUrl")
            val thumbnails =
                if (structured is JSONArray) {
                    (0 until structured.length()).map { structured.opt(it) }
                } else listOf(structured)
            val published =
                page.select("meta[property=og:image], video[poster]").map {
                    it.attr("content").ifBlank { it.attr("poster") }
                } +
                    NoodlePlayback.playlists(page).map { it.optString("image") } +
                    thumbnails.mapNotNull {
                        when (it) {
                            is String -> it
                            is JSONObject ->
                                it.optString("url").ifBlank { it.optString("contentUrl") }
                            else -> null
                        }
                    }
            return published.mapNotNull { Metadata.imageUrl(page.baseUri(), it) }.distinct()
        }

        fun directImage(url: String): String? {
            val address = url.toHttpUrlOrNull() ?: return null
            if (address.host != "img.pvvstream.pro") return null
            val (host, path) =
                wrappedPreview.matchEntire(address.encodedPath)?.destructured ?: return null
            val query = address.encodedQuery?.let { "?$it" }.orEmpty()
            return "https://$host$path$query"
        }
    }
}

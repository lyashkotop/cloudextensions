package com.streambundleextra

import com.cloudextensions.russian.*
import com.lagradost.cloudstream3.ErrorLoadingException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

class ProstoPornoProvider: RussianProvider(SiteSpec(
    id="ProstoPorno", title="ProstoPorno", origin="https://prostoporno.dev",
    cards=".thumb:has(a.img[href*=/videos/]):not(.is_private):not(:has(.is_private))", link="a.img[href]", titleSelector=".title", searchMode="path",
    searchContainer = ".search-result__page > .wideblock",
    tagSelector="#video-info a[href*=/categor], #video-info a[href*=/tag]", descriptionSelector="", related="#relcontent",
    sections=listOf(
        Section("Новинки","/"),
    )
)) {
    override val includeTaxonomyResults = false

    override fun isSearchResult(document: Document, route: PageRequest): Boolean {
        if (document.selectFirst(".search-result__page .headline > h1") == null ||
            document.selectFirst(".search-result__page .no_search_result") != null
        ) return false
        return !isNurseSearch(route.url) || isNurseSearch(document.baseUri())
    }

    override suspend fun page(request: PageRequest): Document {
        val document = super.page(request)
        val accessNotice = document.selectFirst("#player > p")?.ownText().orEmpty()
        if (accessNotice.startsWith("Это личное видео пользователя", ignoreCase = true)) {
            throw ErrorLoadingException("Приватное видео")
        }
        // Album search includes its own pager below the video results.
        val nurseSearch = isNurseSearch(request.url)
        if (!nurseSearch && document.selectFirst(".search-result__page .more-search") == null) return document
        return document.clone().apply {
            select(".search-result__page .more-search").remove()
            if (nurseSearch) {
                selectFirst(spec.searchContainer)?.select(spec.cards)?.filterNot { card ->
                    val title = card.selectFirst(spec.titleSelector)?.text().orEmpty()
                    val details = card.select("a.img[title], a.img img[alt], [rel=tag], [data-tag], a[href*=/tags/], a[href*=/tag/]")
                    SearchListingEvidence.prostoNurseMatches(title) || details.any {
                        sequenceOf(it.text(), it.attr("title"), it.attr("alt"), it.attr("data-tag"))
                            .any(SearchListingEvidence::prostoNurseMatches)
                    }
                }?.forEach { it.remove() }
            }
        }
    }

    private fun isNurseSearch(url: String): Boolean {
        val path = url.toHttpUrlOrNull()?.pathSegments ?: return false
        return path.firstOrNull() == "search" && path.getOrNull(1)?.let(Translation::isProstoNurseQuery) == true
    }

}

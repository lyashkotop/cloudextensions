package com.cloudextensions.sites

import com.cloudextensions.russian.Metadata
import com.cloudextensions.russian.PageRequest
import com.cloudextensions.russian.Playback
import com.cloudextensions.russian.RussianProvider
import com.cloudextensions.russian.Section
import com.cloudextensions.russian.SiteSpec
import com.cloudextensions.russian.VideoCard
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

class PoebonProvider :
    RussianProvider(
        SiteSpec(
            id = "Poebon",
            title = "Poebon",
            origin = "https://v.poebon.pro",
            cards = ".list-videos .item:has(a[href*=/videos/])",
            link = "a[href*=/videos/]",
            titleSelector = ".title",
            titleLanguage = "ru",
            searchMode = "path",
            searchContainer = "#list_videos_videos_list_search_result",
            tagSelector = "#tab_video_info a[href*=/categories/], #tab_video_info a[href*=/tags/]",
            descriptionSelector = "#tab_video_info .item:contains(Русское порно о том как) > em",
            durationSelector = "#tab_video_info span:contains(Длительность) em",
            related = "#list_videos_related_videos",
            sections =
                listOf(
                    Section("Новинки", "/"),
                    Section("Домашнее", "/categories/domashnee/"),
                    Section("Любительское", "/categories/lyubitelskoe/"),
                    Section("БДСМ", "/categories/bdsm/"),
                    Section("Классика", "/categories/klassika/"),
                    Section("Ретро", "/categories/retro/"),
                    Section("Массаж", "/categories/massaj/"),
                    Section("На природе", "/categories/na-prirode/"),
                    Section("Чулки", "/categories/chulki/"),
                    Section("Эротика", "/categories/erotika/"),
                    Section("Анал", "/categories/anal/"),
                    Section("От первого лица", "/categories/pov/"),
                    Section("Зрелые", "/categories/zrelye/"),
                ),
        )
    ) {
    override val requiresListingReview = true

    override fun isSearchResult(document: Document, route: PageRequest): Boolean {
        val expected = route.url.toHttpUrlOrNull() ?: return false
        val actual = document.baseUri().toHttpUrlOrNull() ?: return false
        return expected.host == actual.host &&
            expected.encodedPath.trimEnd('/') == actual.encodedPath.trimEnd('/')
    }

    override fun nativeRelatedCards(document: Document): List<VideoCard> =
        document.select(spec.related).flatMap { Metadata.cards(it, relatedSpec) }

    override fun relatedCategoryUrls(document: Document): List<String> =
        publishedRelatedCategories(document)

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val document = page(PageRequest(data))
        val address = document.baseUri().toHttpUrlOrNull() ?: return false
        val requested = data.toHttpUrlOrNull()?.pathSegments?.getOrNull(1) ?: return false
        if (
            address.host != mainUrl.toHttpUrlOrNull()?.host ||
                address.pathSegments.firstOrNull() != "videos" ||
                address.pathSegments.getOrNull(1) != requested
        )
            return false
        val sources =
            Playback.sources(document).filter { candidate ->
                val file = candidate.url.toHttpUrlOrNull()
                file?.host == address.host &&
                    file.pathSegments.firstOrNull() == "get_file" &&
                    requested in file.pathSegments &&
                    file.pathSegments.any { it.endsWith(".mp4", true) }
            }
        if (sources.isEmpty()) return false
        return Playback.linksFromPage(
            name,
            mainUrl,
            document.baseUri(),
            document,
            sources,
            subtitleCallback,
            callback,
            useResolvedUrl = true,
        )
    }

    private val relatedSpec = spec.copy(cards = ".item:has(a[href*=/videos/])")
}

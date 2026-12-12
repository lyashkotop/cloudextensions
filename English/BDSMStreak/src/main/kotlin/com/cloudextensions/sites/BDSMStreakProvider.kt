package com.cloudextensions.sites

import com.cloudextensions.russian.Metadata
import com.cloudextensions.russian.PageRequest
import com.cloudextensions.russian.Playback
import com.cloudextensions.russian.RussianProvider
import com.cloudextensions.russian.Section
import com.cloudextensions.russian.SiteSpec
import com.cloudextensions.russian.VideoDetail
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document

class BDSMStreakProvider :
    RussianProvider(
        SiteSpec(
            id = "BDSMStreak",
            title = "BDSM Streak",
            origin = "https://bdsmstreak.com",
            cards = "a[href*=/video/]:has(img)",
            link = "a[href]",
            titleSelector = "h2,h3,h4",
            tagSelector = "main a.v2-tag[href*=/search], main .p-4 a[href*=/search]",
            related =
                "main aside section:has(> h3:matchesOwn((?i)^related videos$)), #related-videos, .related-videos",
            sections = listOf(Section("Videos", "/")),
        )
    ) {
    override var lang = "en"
    override val requiresListingReview = true

    override suspend fun searchRequest(term: String): PageRequest =
        PageRequest(
            mainUrl
                .toHttpUrl()
                .newBuilder()
                .encodedPath("/search")
                .addQueryParameter("q", term)
                .build()
                .toString()
        )

    override fun readMetadata(document: Document): VideoDetail {
        val detail = super.readMetadata(document)
        val description = document.selectFirst("meta[property=og:description]")?.attr("content")
        return detail.copy(
            description =
                detail.description.ifBlank { Metadata.description(description, detail.title) }
        )
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val document = page(PageRequest(data))
        if (document.selectFirst("main video[data-vid]") == null) {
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
        val playerPage = document.clone()
        playerPage.select("video:not([data-vid])").remove()
        return Playback.linksFromPage(
            name,
            mainUrl,
            data,
            playerPage,
            emptyList(),
            subtitleCallback,
            callback,
        )
    }
}

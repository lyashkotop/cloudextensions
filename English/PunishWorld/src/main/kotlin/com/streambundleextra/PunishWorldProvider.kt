package com.streambundleextra

import com.cloudextensions.russian.NosoFilesPlayback
import com.cloudextensions.russian.PageRequest
import com.cloudextensions.russian.RussianProvider
import com.cloudextensions.russian.Section
import com.cloudextensions.russian.SiteSpec
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import okhttp3.HttpUrl.Companion.toHttpUrl

class PunishWorldProvider :
    RussianProvider(
        SiteSpec(
            id = "PunishWorld",
            title = "Punishworld",
            origin = "https://punishworld.com",
            cards = ".video-block:has(img)",
            link = "a.thumb[href]",
            titleSelector = ".title",
            tagSelector =
                ".video-tags a, .video-info a[href*=/tag/], #single-wrapper .category-menu.tag " +
                    ".tags-list a[href*=/tag/]",
            descriptionSelector = ".video-description, .video-info .description",
            sections =
                listOf(Section("Latest", "/"), Section("Most viewed", "/?filter=most-viewed")),
        )
    ) {
    override var lang = "en"

    override suspend fun searchRequest(term: String): PageRequest =
        PageRequest(
            mainUrl
                .toHttpUrl()
                .newBuilder()
                .encodedPath("/")
                .addQueryParameter("s", term)
                .build()
                .toString()
        )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = NosoFilesPlayback.links(name, mainUrl, data, subtitleCallback, callback)
}

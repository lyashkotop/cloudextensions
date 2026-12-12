package com.cloudextensions.russian

import com.lagradost.cloudstream3.SearchResponseList
import org.jsoup.nodes.Document

private const val DEFAULT_TIMEOUT_MS = 5300L

interface NoodlePosterSource : PosterSource {
    override val posterTimeoutMs: Long
        get() = DEFAULT_TIMEOUT_MS

    val posterPlaybackReferer: String
        get() = ""

    val fastHomeCovers: Boolean
        get() = false

    fun listingPoster(poster: String?): String? = poster

    fun cachedCover(url: String): String? = null

    fun cachedHomeThumbnail(url: String): String? = null

    fun isRecentHomeCard(url: String): Boolean = false

    suspend fun searchCategoryPage(category: String, page: Int): SearchResponseList? = null

    override suspend fun resolvePoster(
        url: String,
        poster: String?,
        headers: Map<String, String>,
    ): String? = poster ?: Metadata.savedPoster(url)

    suspend fun posterPage(url: String): Document

    fun rememberNoodlePosters(url: String, page: Document) {
        Metadata.rememberPoster(url, page.selectFirst("meta[property=og:image]")?.attr("content"))
    }
}

package com.cloudextensions.russian

import java.net.URI
import java.util.LinkedHashMap

private const val INITIAL_CAPACITY = 16
private const val LOAD_FACTOR = .75f
private const val HISTORY_SIZE = 4

data class SparseFirstPage(val minimum: Int, val retryBudgetMs: Long, val relatedReserveMs: Long)

interface SearchPolicy {
    val listingTimeoutMs: Long?
        get() = null

    val firstPageReviewTarget: Int?
        get() = null

    val sparseFirstPage: SparseFirstPage?
        get() = null

    val russianTitlesOnly: Boolean
        get() = false

    val translateQueries: Boolean
        get() = true

    val requiresListingReview: Boolean
        get() = false

    val requiresSearchReview: Boolean
        get() = requiresListingReview

    val preferredTitleLanguage: String
        get() = ""

    suspend fun fullTitle(url: String): String? = null
}

interface SearchMetadataSource {
    suspend fun searchMetadata(url: String): VideoDetail
}

interface OfflineCatalogue {
    fun isOfflineCategory(url: String): Boolean

    suspend fun savedVideo(url: String): com.lagradost.cloudstream3.LoadResponse?
}

interface DetailTagSource {
    suspend fun missingTags(url: String): List<String>
}

/** Only application code is packaged; CloudStream, Kotlin and HTTP libraries come from the host. */
data class Section(val name: String, val path: String)

data class SiteSpec(
    val id: String,
    val title: String,
    val origin: String,
    val cards: String,
    val link: String,
    val titleSelector: String,
    val sections: List<Section>,
    val searchMode: String = "get",
    val tagSelector: String = "",
    val descriptionSelector: String = "",
    val related: String =
        "#related-videos, #relateddiv, .related-videos, .related, .related-videos-holder, #list_videos_related_videos",
    val detailTitleSelector: String = "",
    val durationSelector: String = "",
    val titleLanguage: String = "",
    val searchContainer: String = "",
    val searchSections: List<Section> = emptyList(),
)

data class VideoCard(
    val title: String,
    val url: String,
    val poster: String?,
    val duration: String = "",
    val tags: List<String> = emptyList(),
)

data class VideoDetail(
    val title: String,
    val poster: String?,
    val description: String,
    val tags: List<String>,
    val duration: String,
    val year: Int?,
)

data class PageRequest(
    val url: String,
    val data: Map<String, String>? = null,
    val allowNotFound: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
)

class BoundedMap<K, V>(private val capacity: Int) :
    LinkedHashMap<K, V>(INITIAL_CAPACITY, LOAD_FACTOR, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?) = size > capacity
}

/** Keeps page one and a small window of recently used pages under the owner's lock. */
internal class SearchPageWindow<T> {
    private var first: T? = null
    private val recent = BoundedMap<Int, T>(HISTORY_SIZE)

    operator fun get(page: Int): T? = if (page == 1) first else recent[page]

    operator fun set(page: Int, value: T) {
        if (page == 1) first = value else recent[page] = value
    }

    fun clearFirst() {
        first = null
    }
}

internal fun absolute(base: String, value: String?): String? =
    try {
        val raw = value.orEmpty().trim()
        if (raw.isEmpty() || raw.startsWith("data:") || raw.startsWith("javascript:") || raw == "#")
            null
        else
            (URI(raw).takeIf { it.isAbsolute } ?: URI(base).resolve(raw))
                .normalize()
                .toString()
                .takeIf { it.startsWith("http://") || it.startsWith("https://") }
    } catch (_: Exception) {
        null
    }

internal fun videoKey(url: String): String =
    try {
        val u = URI(url)
        val path = u.rawPath.orEmpty().trimEnd('/')
        val host = u.host.orEmpty().removePrefix("www.")
        val hcVideo =
            path
                .takeIf { host == "hcbdsm.com" && it.startsWith("/video/") }
                ?.removePrefix("/video/")
                ?.substringBefore('/')
                ?.takeIf { it.isNotEmpty() && it.all { char -> char in '0'..'9' } }
        val pervertiumVideo =
            path
                .takeIf { host == "pervertium.com" && it.startsWith("/videos/") }
                ?.removePrefix("/videos/")
                ?.substringBefore('/')
                ?.takeIf { it.isNotEmpty() && it.all { char -> char in '0'..'9' } }
        // On the bare /out route, l is the video identity, even if the destination cannot be
        // decoded.
        val outboundTubeBDSM =
            host == "tubebdsm.com" && (path == "/out" || path.startsWith("/out/"))
        // Every migrated provider uses a path ID. Strip only tracking parameters; retain meaningful
        // query IDs.
        val tracking = setOf("Li", "Lii", "Lt", "Sn", "utm_source", "utm_medium", "utm_campaign")
        val query =
            u.rawQuery
                .orEmpty()
                .split('&')
                .filter { param ->
                    val key = param.substringBefore('=')
                    param.isNotBlank() &&
                        key !in tracking &&
                        !(outboundTubeBDSM && (key == "c" || key == "l" && path != "/out"))
                }
                .joinToString("&")
        if (hcVideo != null) "$host/video/$hcVideo"
        else if (pervertiumVideo != null) "$host/videos/$pervertiumVideo"
        else "$host$path" + if (query.isEmpty()) "" else "?$query"
    } catch (_: Exception) {
        url.substringBefore('#')
    }

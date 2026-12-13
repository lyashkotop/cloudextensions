package com.cloudextensions.russian

import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.sync.Mutex

internal const val SEARCH_PAGE_MINIMUM = 5
internal const val SEARCH_POSTER_COUNT = 3
internal const val LISTING_TIMEOUT_MS = 22_000L
internal const val NS_PER_MS = 1_000_000L
internal const val SEARCH_PAGE_SIZE = 20
private const val BUFFER_PAGES = 3
internal const val SEARCH_BUFFER_SIZE = SEARCH_PAGE_SIZE * BUFFER_PAGES
internal const val NOODLE_SEARCH_PAGE_SIZE = 12
private const val MAX_UPSTREAM_PAGES_PER_EXPANSION = 4
private const val VERIFIED_SEARCH_CACHE_NANOS = 86_400_000_000_000L
private const val SEARCH_CACHE_NANOS = 20_000_000_000L

internal fun confirmedPosters(items: List<SearchResponse>) =
    items.take(SEARCH_POSTER_COUNT).all(SearchPosters::confirmed)

internal data class FirstSearchBatch(
    val response: SearchResponseList,
    val complete: Boolean = true,
)

internal data class CompletedFirstSearch(
    val response: SearchResponseList,
    val history: SearchHistory,
)

internal data class SearchCandidates(
    val cards: List<SearchResponse>,
    val reviewRank: Map<String, Int>,
    val categoryKeys: Set<String>,
    val retried: Set<String> = emptySet(),
)

internal data class SavedSearchPage(
    val response: SearchResponseList,
    val nextSourcePage: Int,
    val canFetch: Boolean,
    val pending: SearchCandidates?,
)

internal class SearchHistory {
    val mutex = Mutex()
    @Volatile var reuseFirstUntil = System.nanoTime() + LISTING_TIMEOUT_MS * NS_PER_MS
    val pages = SearchPageWindow<SavedSearchPage>()
    val firstSeenAt = mutableMapOf<String, Int>()
    var latestPage = 0
    var reviewRank: Map<String, Int> = emptyMap()
    var categoryKeys: Set<String> = emptySet()
    @Volatile var pendingFirst: Deferred<CompletedFirstSearch>? = null
    var taxonomy: List<Section>? = null
    val taxonomyEnds = mutableMapOf<String, Int>()
    val aliasEnds = mutableMapOf<String, Int>()

    fun seenBefore(page: Int) =
        firstSeenAt.asSequence().filter { it.value < page }.mapTo(hashSetOf()) { it.key }

    fun candidates(cards: List<SearchResponse>) = SearchCandidates(cards, reviewRank, categoryKeys)

    fun save(
        page: Int,
        result: SavedSearchPage,
        sameFilter: Boolean,
        keys: (SearchResponse) -> Set<String>,
    ) {
        if (page == 1) reuseFirstUntil = reuseDeadline(result.response, sameFilter)
        val previous = pages[page - 1]
        if (previous?.pending != null) pages[page - 1] = previous.copy(pending = null)
        pages[page] = result
        for (card in result.response.items) for (key in keys(card)) {
            if (page < (firstSeenAt[key] ?: Int.MAX_VALUE)) firstSeenAt[key] = page
        }
        latestPage = maxOf(latestPage, page)
    }

    private fun reuseDeadline(response: SearchResponseList, sameFilter: Boolean): Long {
        val items = response.items
        return when {
            items.isEmpty() || !sameFilter -> 0L
            pendingFirst != null -> System.nanoTime() + SEARCH_CACHE_NANOS
            response.hasNext && items.size < SEARCH_PAGE_MINIMUM -> 0L
            confirmedPosters(items) -> System.nanoTime() + VERIFIED_SEARCH_CACHE_NANOS
            else -> System.nanoTime() + SEARCH_CACHE_NANOS
        }
    }
}

// One CloudStream page may consume several source pages and leave a partially reviewed batch.
internal class SearchCursor(page: Int, previous: SavedSearchPage?) {
    var nextSourcePage = previous?.nextSourcePage ?: page
        private set

    var pending = previous?.pending
    var canFetch = previous?.canFetch ?: true
        private set

    val hasNext
        get() = pending != null || canFetch

    var complete = true
        private set

    private var remaining = MAX_UPSTREAM_PAGES_PER_EXPANSION
    private var fetchedExtra = false

    fun canRequest(extra: Boolean, size: Int): Boolean =
        canFetch && if (extra) !fetchedExtra && size < SEARCH_PAGE_SIZE * 2 else remaining > 0

    fun advance(response: SearchResponseList, finished: Boolean, extra: Boolean) {
        if (extra) fetchedExtra = true
        complete = finished
        canFetch = !finished || response.hasNext
        if (finished) {
            nextSourcePage++
            remaining--
        }
    }

    fun resumeFirst(cards: SearchCandidates, hasNext: Boolean) {
        pending = cards
        canFetch = hasNext
        nextSourcePage = 2
        complete = true
    }

    fun needsBatch(timing: SearchTiming, size: Int, deadline: Long, onlyRetries: Boolean): Boolean {
        val enough = size >= timing.minimum
        val canFill = timing.firstPage && !enough && hasNext && !timing.retryExpired
        if (canFill) timing.fast = false
        return when {
            !complete || enough -> false
            !canFill && remainingMillis(deadline) <= 0 -> false
            onlyRetries -> canFill && canFetch
            else -> true
        }
    }

    fun capacity(noodle: Boolean, extra: Boolean): Int =
        when {
            noodle -> NOODLE_SEARCH_PAGE_SIZE
            !extra -> SEARCH_PAGE_SIZE
            pending != null -> SEARCH_BUFFER_SIZE
            else -> SEARCH_PAGE_SIZE * 2
        }

    fun saved(response: SearchResponseList) =
        SavedSearchPage(response, nextSourcePage, canFetch, pending)
}

package com.cloudextensions.russian

import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.newSearchResponseList
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Both catalogues share the same watch IDs even when the host or tracking parameters change. */
class NoodleCatalogue {
    private data class SearchSnapshot(val response: SearchResponseList, val savedAt: Long)

    private class Feed {
        val mutex = Mutex()
        val pages = mutableMapOf<Int, Set<String>>()
        var firstSearchPage: SearchSnapshot? = null
    }

    private val feeds = BoundedMap<String, Feed>(32)

    suspend fun page(key: String, number: Int, fetch: suspend () -> List<SearchResponse>): List<SearchResponse> {
        val feed = synchronized(feeds) { feeds.getOrPut(key) { Feed() } }
        return feed.mutex.withLock { feed.freshCards(number, fetch()) }
    }

    suspend fun searchPage(key: String, number: Int, fetch: suspend () -> SearchResponseList): SearchResponseList {
        val feed = synchronized(feeds) { feeds.getOrPut(key) { Feed() } }
        return feed.mutex.withLock {
            if (number == 1) {
                val saved = feed.firstSearchPage
                if (saved != null && System.nanoTime() - saved.savedAt < 20_000_000_000L) return@withLock saved.response
            }
            val page = fetch()
            val fresh = feed.freshCards(number, page.items)
            val response = newSearchResponseList(fresh, page.hasNext)
            if (number == 1 && fresh.isNotEmpty()) feed.firstSearchPage = SearchSnapshot(response, System.nanoTime())
            response
        }
    }

    private fun Feed.freshCards(number: Int, cards: List<SearchResponse>): List<SearchResponse> {
        if (number == 1) pages.clear()
        val earlier = pages.asSequence().filter { it.key < number }.flatMap { it.value.asSequence() }.toSet()
        return distinct(cards).filter { identity(it.url) !in earlier }.also { fresh ->
            pages[number] = fresh.mapTo(mutableSetOf()) { identity(it.url) }
        }
    }

    companion object {
        private val videoId = Regex("""-?\d+_\d+""")

        fun distinct(cards: List<SearchResponse>, current: String? = null): List<SearchResponse> {
            val excluded = current?.let(::identity)
            return cards.distinctBy { identity(it.url) }.filter { identity(it.url) != excluded }
        }

        internal fun identity(url: String): String {
            val path = url.toHttpUrlOrNull()?.pathSegments.orEmpty()
            val id = path.getOrNull(1)
            if (path.firstOrNull() == "watch" && !id.isNullOrBlank()) return "watch:$id"
            if (path.firstOrNull() in setOf("video", "embed") && id != null && videoId.matches(id)) return "watch:$id"
            return videoKey(url)
        }
    }
}

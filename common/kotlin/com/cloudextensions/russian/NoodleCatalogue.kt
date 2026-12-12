package com.cloudextensions.russian

import com.lagradost.cloudstream3.SearchResponse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val FEED_LIMIT = 32

/** Both catalogues share the same watch IDs even when the host or tracking parameters change. */
class NoodleCatalogue {
    private class Feed {
        val mutex = Mutex()
        val pages = mutableMapOf<Int, Set<String>>()
    }

    private val feeds = BoundedMap<String, Feed>(FEED_LIMIT)

    suspend fun page(
        key: String,
        number: Int,
        fetch: suspend () -> List<SearchResponse>,
    ): List<SearchResponse> {
        val feed = synchronized(feeds) { feeds.getOrPut(key) { Feed() } }
        return feed.mutex.withLock {
            val cards = distinct(fetch())
            if (number == 1) feed.pages.clear()
            val earlier =
                feed.pages
                    .asSequence()
                    .filter { it.key < number }
                    .flatMap { it.value.asSequence() }
                    .toSet()
            cards
                .filter { keys(it.url).none(earlier::contains) }
                .also { fresh ->
                    feed.pages[number] = fresh.flatMapTo(mutableSetOf()) { keys(it.url) }
                }
        }
    }

    companion object {
        private val videoId = Regex("""-?\d+_\d+""")

        fun distinct(cards: List<SearchResponse>, current: String? = null): List<SearchResponse> {
            val seen = current?.let(::keys)?.toMutableSet() ?: hashSetOf()
            return cards.filter { card ->
                val identities = keys(card.url)
                if (identities.any(seen::contains)) false
                else {
                    seen.addAll(identities)
                    true
                }
            }
        }

        internal fun keys(url: String): Set<String> =
            setOfNotNull(identity(url), Metadata.listingReuploadKey("NoodleMagazine", url))

        fun identity(url: String): String {
            val path = url.toHttpUrlOrNull()?.pathSegments.orEmpty()
            val id = path.getOrNull(1)
            if (path.firstOrNull() == "watch" && !id.isNullOrBlank()) return "watch:$id"
            if (path.firstOrNull() in setOf("video", "embed") && id != null && videoId.matches(id))
                return "watch:$id"
            return videoKey(url)
        }
    }
}

package com.cloudextensions.russian

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.newHomePageResponse
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val CACHED_PAGES = 16
private const val CACHED_FEEDS = 64

/**
 * Mix real cards without skipping a source cursor or fetching the same page twice while scrolling.
 */
internal class RandomHome(
    private val identity: (SearchResponse) -> String,
    private val identities: (SearchResponse) -> Set<String> = { setOf(identity(it)) },
) {
    private fun unique(
        cards: List<SearchResponse>,
        seen: MutableSet<String> = hashSetOf(),
    ): List<SearchResponse> =
        cards.filter { card ->
            val keys = identities(card)
            if (keys.any(seen::contains)) false
            else {
                seen.addAll(keys)
                true
            }
        }

    private class Feed {
        val mutex = Mutex()
        var splitOpening = false
        val pages = BoundedMap<Int, HomePageResponse>(CACHED_PAGES)
    }

    private val feeds = BoundedMap<Pair<String, String>, Feed>(CACHED_FEEDS)

    suspend fun page(
        number: Int,
        request: MainPageRequest,
        alreadyRandom: Boolean,
        lookAheadMillis: Long,
        openingSize: Int? = null,
        fetch: suspend (Int) -> HomePageResponse?,
    ): HomePageResponse? {
        val feed = synchronized(feeds) { feeds.getOrPut(request.name to request.data) { Feed() } }
        return feed.mutex.withLock {
            if (number != 1) {
                feed.pages[number]?.let {
                    return@withLock it
                }
                val sourcePage = if (feed.splitOpening) number - 1 else number
                return@withLock fetch(sourcePage)?.let { response ->
                    val rows =
                        response.items.map { row ->
                            val seen =
                                feed.pages
                                    .asSequence()
                                    .filter { it.key < number }
                                    .flatMap { it.value.items.asSequence() }
                                    .filter { it.name == row.name }
                                    .flatMap { it.list.asSequence() }
                                    .flatMap { identities(it).asSequence() }
                                    .toMutableSet()
                            val cards = unique(row.list, seen)
                            row.copy(list = if (alreadyRandom) cards else cards.shuffled())
                        }
                    newHomePageResponse(rows, response.hasNext).also { feed.pages[number] = it }
                }
            }

            val first = fetch(1) ?: return@withLock null
            feed.splitOpening = false
            if (alreadyRandom) {
                feed.pages.clear()
                return@withLock newHomePageResponse(
                        first.items.map { it.copy(list = unique(it.list)) },
                        first.hasNext,
                    )
                    .also { feed.pages[1] = it }
            }
            val previous =
                feed.pages[1]?.items.orEmpty().associate {
                    it.name to it.list.firstOrNull()?.let(identity)
                }
            val second =
                if (
                    first.hasNext && lookAheadMillis > 0 && first.items.any { it.list.isNotEmpty() }
                ) {
                    RequestLimits.optional(lookAheadMillis) { fetch(2) }
                        ?.takeIf { next ->
                            next.items.map { it.name } == first.items.map { it.name }
                        }
                } else null

            val deferred = mutableListOf<HomePageList>()
            val rows =
                first.items.mapIndexed { index, row ->
                    val leading = unique(row.list)
                    val leadingKeys = leading.mapTo(hashSetOf(), identity)
                    val seen = leading.flatMapTo(hashSetOf(), identities)
                    val following = unique(second?.items?.get(index)?.list.orEmpty(), seen)
                    val mixed = (leading + following).shuffled().toMutableList()
                    val count = leading.size
                    if (
                        count > 0 &&
                            following.isNotEmpty() &&
                            mixed.take(count).all { identity(it) in leadingKeys }
                    ) {
                        val swap = mixed.indexOfFirst { identity(it) !in leadingKeys }
                        val displaced = mixed[count - 1]
                        mixed[count - 1] = mixed[swap]
                        mixed[swap] = displaced
                    }
                    val visible = mixed.take(count)
                    val different =
                        if (visible.size > 1 && identity(visible.first()) == previous[row.name]) {
                            visible.drop(1) + visible.first()
                        } else visible
                    deferred += row.copy(list = mixed.drop(count))
                    row.copy(list = different)
                }

            feed.pages.clear()
            // A costly detail check runs per card. Save the rest of the first native
            // page as the next CloudStream page, without skipping the native cursor.
            if (openingSize != null && second == null && rows.any { it.list.size > openingSize }) {
                feed.splitOpening = true
                val tail = rows.map { it.copy(list = it.list.drop(openingSize)) }
                feed.pages[2] = newHomePageResponse(tail, first.hasNext)
                val opening = rows.map { it.copy(list = it.list.take(openingSize)) }
                return@withLock newHomePageResponse(opening, true).also { feed.pages[1] = it }
            }
            if (second != null && deferred.any { it.list.isNotEmpty() }) {
                feed.pages[2] = newHomePageResponse(deferred, second.hasNext)
            }
            newHomePageResponse(rows, first.hasNext).also { feed.pages[1] = it }
        }
    }
}

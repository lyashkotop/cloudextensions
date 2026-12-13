package com.cloudextensions.russian

import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

private const val BACKUP_DELAY_MS = 300L
private const val PROBE_MS = 450L
private const val REPAIR_MS = 650L
private const val MAX_POSTERS = 3

internal object SearchPosters {
    private const val VISIBLE = 3
    private const val CANDIDATES = 9
    private const val COVER_BUDGET_MS = 1_650L
    private const val DECODE_BUDGET_MS = 550L

    suspend fun precheck(items: List<SearchResponse>) = coroutineScope {
        items.map { card -> async { verify(card, decode = false) } }.awaitAll()
        Unit
    }

    suspend fun prepareAll(
        items: List<SearchResponse>,
        budgetMs: Long,
        repair: suspend (MovieSearchResponse) -> MovieSearchResponse,
    ): List<SearchResponse> {
        val ready = ConcurrentHashMap<Int, MovieSearchResponse>()
        withTimeoutOrNull(budgetMs) {
            coroutineScope {
                items
                    .mapIndexedNotNull { index, card ->
                        if (
                            card !is MovieSearchResponse ||
                                card.posterUrl?.startsWith("file:") == true && confirmed(card)
                        ) {
                            null
                        } else async { ready[index] = repair(card) }
                    }
                    .awaitAll()
            }
        }
        return items.mapIndexed { index, card -> ready[index] ?: card }
    }

    suspend fun prepare(
        items: List<SearchResponse>,
        deadline: Long,
        repair: suspend (MovieSearchResponse) -> MovieSearchResponse,
        defer: (MovieSearchResponse) -> Unit = {},
        coverBudgetMs: Long? = null,
        preserveOrder: Boolean = false,
        visible: Int = VISIBLE,
    ): List<SearchResponse> {
        val budget = minOf(coverBudgetMs ?: COVER_BUDGET_MS, remainingMillis(deadline))
        if (items.isEmpty() || budget <= 0) return items
        val ready = ConcurrentHashMap<Int, SearchResponse>()
        val candidates = items.take(CANDIDATES)
        val leading = minOf(visible, candidates.size)

        withTimeoutOrNull(budget) {
            coroutineScope {
                val leadingChecks =
                    (0 until leading).map { index ->
                        async {
                            val original = candidates[index]
                            if (verify(original)) {
                                ready[index] = original
                            } else if (original is MovieSearchResponse) {
                                val repaired = repair(original)
                                if (repaired.posterUrl != original.posterUrl && verify(repaired))
                                    ready[index] = repaired
                            }
                        }
                    }
                // Give the requested order a head start. Check later cards only when a visible
                // photo may be missing.
                val backup = async {
                    if (preserveOrder || candidates.size <= leading) return@async
                    delay(BACKUP_DELAY_MS)
                    for (start in leading until candidates.size step visible) {
                        if ((0 until leading).all(ready::containsKey)) break
                        (start until minOf(start + visible, candidates.size))
                            .map { index ->
                                async {
                                    if (verify(candidates[index], decode = false))
                                        ready[index] = candidates[index]
                                }
                            }
                            .awaitAll()
                        if (ready.size >= leading) break
                    }
                }
                leadingChecks.awaitAll()
                if ((0 until leading).all(ready::containsKey)) backup.cancel() else backup.await()
            }
        }
        // Move only enough verified cards to fill the first row, preserving the relative order of
        // all other cards.
        val first = ready.keys.sorted().take(visible)
        val ordered =
            if (preserveOrder) items.mapIndexed { index, card -> ready[index] ?: card }
            else
                first.map { ready.getValue(it) } +
                    items.mapIndexedNotNull { index, card -> if (index in first) null else card }
        val deferredCount = if (first.size < leading) leading else 0
        for (index in 0 until deferredCount) {
            if (ready.containsKey(index)) continue
            (candidates[index] as? MovieSearchResponse)?.let(defer)
        }
        ImagePrefetch.warm(ordered.take(visible), priority = true)
        return ordered
    }

    private fun localPosterExists(url: String) =
        runCatching { File(URI(url)).isFile }.getOrDefault(false)

    fun confirmed(card: SearchResponse): Boolean {
        val url = card.posterUrl?.takeIf(String::isNotBlank) ?: return false
        return if (url.startsWith("file:")) localPosterExists(url)
        else PosterRequests.confirmed(url, card.posterHeaders.orEmpty())
    }

    private suspend fun verify(card: SearchResponse, decode: Boolean = true): Boolean {
        val url = card.posterUrl?.takeIf(String::isNotBlank) ?: return false
        val headers = card.posterHeaders.orEmpty()
        return when {
            url.startsWith("file:") -> localPosterExists(url)
            PosterRequests.confirmed(url, headers) -> true
            Metadata.imageUrl(card.url, url) == null -> false
            PosterRequests.knownUnavailable(url, headers) -> false
            decode &&
                withTimeoutOrNull(DECODE_BUDGET_MS) { ImagePrefetch.await(url, headers) } == true ->
                true
            else -> PosterRequests.available(url, headers, PROBE_MS)
        }
    }

    suspend fun repairFromDetail(card: MovieSearchResponse): MovieSearchResponse =
        withContext(Network.CacheDetail) {
            val document =
                RequestLimits.optional(REPAIR_MS) {
                    Network.page(
                        PageRequest(card.url),
                        card.posterHeaders.orEmpty()["Referer"] ?: card.url,
                    )
                } ?: return@withContext card
            val base = document.baseUri()
            if (videoKey(base) != videoKey(card.url)) return@withContext card
            val thumbnail = Metadata.ownVideo(document)?.opt("thumbnailUrl")
            val thumbnails =
                if (thumbnail is JSONArray) {
                    (0 until thumbnail.length()).map { thumbnail.opt(it) }
                } else listOf(thumbnail)
            val structured =
                thumbnails.mapNotNull {
                    when (it) {
                        is String -> it
                        is JSONObject -> it.optString("url").ifBlank { it.optString("contentUrl") }
                        else -> null
                    }
                }
            val declared =
                document
                    .select(
                        "meta[property=og:image], meta[name=og:image], video[poster], link[rel=image_src]"
                    )
                    .map {
                        it.attr("content").ifBlank { it.attr("poster").ifBlank { it.attr("href") } }
                    }
            val candidates =
                (structured + declared)
                    .mapNotNull { Metadata.imageUrl(base, it) }
                    .distinct()
                    .filterNot { it == card.posterUrl }
                    .take(MAX_POSTERS)
            coroutineScope {
                candidates
                    .map { image ->
                        async {
                            val headers =
                                Network.replacementImageHeaders(
                                    image,
                                    card.url,
                                    card.posterHeaders.orEmpty(),
                                )
                            card.copy(posterUrl = image, posterHeaders = headers).takeIf {
                                verify(it)
                            }
                        }
                    }
                    .awaitAll()
                    .firstOrNull { it != null } ?: card
            }
        }
}

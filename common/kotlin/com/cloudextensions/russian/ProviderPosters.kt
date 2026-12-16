package com.cloudextensions.russian

import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieSearchResponse
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private const val POSTER_SLOTS = 12
private const val POSTER_CACHE_SIZE = 256
private const val POSTER_TTL_NS = 90_000_000_000L
private const val POSTER_QUEUE_SIZE = 48
private const val NOODLE_WORKERS = 3
private const val COVER_NS = 1_200_000_000L
private const val DETAIL_MARGIN_NS = 950_000_000L
private const val STRIP_POSTER_MS = 1_900L
private const val HOME_POSTER_MS = 350L
private const val NOODLE_POSTER_MS = 4_800L
private const val REPLACEMENT_MS = 1_600L
private const val EXISTING_POSTER_REPAIR_MS = 250L

internal fun resolvedPosterHeaders(
    poster: String,
    url: String,
    headers: Map<String, String>,
): Map<String, String> =
    if (poster.startsWith("file:")) emptyMap()
    else Network.replacementImageHeaders(poster, url, headers)

private fun confirmedPoster(existing: String?, headers: Map<String, String>) =
    existing != null &&
        (PosterRequests.confirmed(existing, headers) ||
            existing.startsWith("file:") &&
                runCatching { File(URI(existing)).isFile }.getOrDefault(false))

internal class ProviderPosters(
    private val source: MainAPI,
    private val providerId: String?,
    private val detailPrefetch: CoroutineScope,
) {
    private val preferRussianSearch = providerId == "NoodleMagazine"
    private val supportsCachedCovers = source is NoodlePosterSource || providerId == "Strip2"
    private val posterPermits = Semaphore(POSTER_SLOTS)

    private data class PosterKey(
        val video: String,
        val poster: String?,
        val headers: Map<String, String>,
    )

    private val resolvedPosters =
        java.util.Collections.synchronizedMap(
            BoundedMap<PosterKey, Pair<Long, String>>(POSTER_CACHE_SIZE)
        )

    private fun cachedPoster(key: PosterKey): String? =
        resolvedPosters[key]
            ?.takeIf {
                System.nanoTime() - it.first < POSTER_TTL_NS &&
                    (!it.second.startsWith("file:") ||
                        runCatching { File(URI(it.second)).isFile }.getOrDefault(false))
            }
            ?.second

    private suspend fun PosterSource.resolveCached(
        url: String,
        poster: String?,
        headers: Map<String, String>,
        home: Boolean = false,
        timeoutMs: Long = posterTimeoutMs,
    ): String? {
        val key = PosterKey(videoKey(url), poster, headers.toMap())
        cachedPoster(key)?.let {
            return it
        }
        suspend fun resolve() =
            if (home) resolveHomePoster(url, poster, headers)
            else resolvePoster(url, poster, headers)
        val resolved =
            if (!home && preferRussianSearch) {
                posterPermits.withPermit { RequestLimits.optional(timeoutMs) { resolve() } }
            } else RequestLimits.optional(timeoutMs) { posterPermits.withPermit { resolve() } }
        if (resolved != null && resolved != poster)
            resolvedPosters[key] = System.nanoTime() to resolved
        return resolved
    }

    private val queuedHomePosters = ConcurrentHashMap.newKeySet<String>()
    private val pendingHomePosters by lazy {
        Channel<MovieSearchResponse>(POSTER_QUEUE_SIZE).also { queue ->
            repeat(if (source is NoodlePosterSource) NOODLE_WORKERS else 2) {
                detailPrefetch.launch {
                    val provider = source as? PosterSource ?: return@launch
                    for (card in queue) {
                        try {
                            val headers = card.posterHeaders.orEmpty()
                            val poster = provider.resolveCached(card.url, card.posterUrl, headers)
                            if (poster != null && poster != card.posterUrl) {
                                Metadata.rememberPoster(card.url, poster)
                                ImagePrefetch.warm(
                                    poster,
                                    resolvedPosterHeaders(poster, card.url, headers),
                                )
                            }
                        } catch (_: LinkageError) {} finally {
                            queuedHomePosters.remove(videoKey(card.url))
                        }
                    }
                }
            }
        }
    }

    fun queueHomePoster(card: MovieSearchResponse) {
        if (!supportsCachedCovers) return
        queuePoster(card)
    }

    private fun queuePoster(card: MovieSearchResponse) {
        val key = videoKey(card.url)
        if (queuedHomePosters.add(key) && pendingHomePosters.trySend(card).isFailure) {
            queuedHomePosters.remove(key)
        }
    }

    fun fastHomeCards(
        items: List<SearchResponse>,
        priorityCount: Int = PRIORITY_CARDS,
    ): List<SearchResponse> =
        items.mapIndexed { index, card ->
            if (card !is MovieSearchResponse) return@mapIndexed card
            val headers = card.posterHeaders.orEmpty()
            val original = card.posterUrl

            val cached = cachedSearchPoster(card)
            if (cached.posterUrl != null && cached.posterUrl != original) cached
            else {
                val missing =
                    when {
                        original.isNullOrBlank() -> true
                        index < priorityCount && !PosterRequests.confirmed(original, headers) ->
                            true
                        else -> PosterRequests.knownUnavailable(original, headers)
                    }
                if (missing) queueHomePoster(card)
                card
            }
        }

    suspend fun repairSearchPoster(card: MovieSearchResponse): MovieSearchResponse {
        val provider = source as? PosterSource ?: return SearchPosters.repairFromDetail(card)
        val headers = card.posterHeaders.orEmpty()
        val poster =
            if (provider is NoodlePosterSource && preferRussianSearch) {
                Network.catalogue {
                    provider.resolveCached(card.url, card.posterUrl, headers, timeoutMs = 7_800L)
                }
            } else provider.resolveCached(card.url, card.posterUrl, headers)
        return when {
            poster != null && poster != card.posterUrl -> {
                Metadata.rememberPoster(card.url, poster)
                card.copy(
                    posterUrl = poster,
                    posterHeaders = resolvedPosterHeaders(poster, card.url, headers),
                )
            }
            provider is NoodlePosterSource -> card
            else -> SearchPosters.repairFromDetail(card)
        }
    }

    fun cachedSearchPoster(item: SearchResponse): SearchResponse {
        if (item !is MovieSearchResponse || !supportsCachedCovers) return item
        val headers = item.posterHeaders.orEmpty()
        val original = item.posterUrl
        val image =
            (source as? NoodlePosterSource)?.cachedCover(item.url)
                ?: cachedPoster(PosterKey(videoKey(item.url), original, headers))
                ?: (source as? NoodlePosterSource)?.listingPoster(original)?.takeUnless {
                    it == original
                }
        return if (image == null) item
        else
            item.copy(
                posterUrl = image,
                posterHeaders = resolvedPosterHeaders(image, item.url, headers),
            )
    }

    suspend fun withResolvedPosters(
        items: List<SearchResponse>,
        missingOnly: Boolean = false,
        home: Boolean = false,
    ): List<SearchResponse> = coroutineScope {
        val provider = source as? PosterSource ?: return@coroutineScope items
        items
            .mapIndexed { index, item ->
                async {
                    if (
                        item !is MovieSearchResponse ||
                            (missingOnly && !item.posterUrl.isNullOrBlank())
                    )
                        return@async item
                    val headers = item.posterHeaders.orEmpty()
                    val original = item.posterUrl
                    val poster =
                        if (
                            provider.reuseConfirmedPosters &&
                                original != null &&
                                PosterRequests.confirmed(original, headers)
                        ) {
                            original
                        } else {
                            provider.resolveCached(item.url, original, headers, home)
                        }
                    val ready =
                        if (poster == null || poster == item.posterUrl) item
                        else {
                            Metadata.rememberPoster(item.url, poster)
                            item.copy(
                                posterUrl = poster,
                                posterHeaders = resolvedPosterHeaders(poster, item.url, headers),
                            )
                        }
                    if (index < PRIORITY_CARDS) ImagePrefetch.warm(listOf(ready), priority = true)
                    ready
                }
            }
            .awaitAll()
    }

    private inner class DetailPoster(val result: MovieLoadResponse, val url: String) {
        private val noodle = source as? NoodlePosterSource
        private val fromHome = noodle?.isRecentHomeCard(url) == true
        private val existing =
            if (fromHome) noodle?.listingPoster(result.posterUrl) ?: result.posterUrl
            else result.posterUrl
        private val headers = Network.imageHeaders(existing, url) + result.posterHeaders.orEmpty()
        private val missing =
            existing.isNullOrBlank() || PosterRequests.knownUnavailable(existing, headers)

        private fun budget(background: Boolean): Long? =
            when {
                preferRussianSearch && !missing -> null
                noodle == null && confirmedPoster(existing, headers) -> null
                providerId == "Strip2" -> STRIP_POSTER_MS
                fromHome -> HOME_POSTER_MS
                noodle != null && !background -> NOODLE_POSTER_MS
                missing -> REPLACEMENT_MS
                else -> EXISTING_POSTER_REPAIR_MS
            }

        suspend fun apply(background: Boolean, warm: Boolean) {
            val local =
                noodle?.cachedCover(url) ?: if (fromHome) noodle?.cachedHomeThumbnail(url) else null
            val poster = local ?: resolve(background, warm)
            result.posterHeaders =
                if (poster != null && poster != result.posterUrl) {
                    Metadata.rememberPoster(url, poster)
                    result.posterUrl = poster
                    resolvedPosterHeaders(poster, url, headers)
                } else headers
            if (warm) ImagePrefetch.warm(result.posterUrl, result.posterHeaders.orEmpty())
        }

        private suspend fun resolve(background: Boolean, warm: Boolean): String? {
            val timeout = budget(background)
            if (source !is PosterSource || timeout == null) return existing
            if (warm && !missing) ImagePrefetch.warm(existing, headers)
            val poster = source.resolveCached(url, existing, headers, timeoutMs = timeout)
            return if (poster != null && !PosterRequests.knownUnavailable(poster, headers)) poster
            else {
                queuePoster(
                    source.newMovieSearchResponse(result.name, url, TvType.NSFW) {
                        posterUrl = existing
                        posterHeaders = headers
                    }
                )
                existing
            }
        }
    }

    suspend fun detail(result: MovieLoadResponse, url: String, background: Boolean, warm: Boolean) =
        DetailPoster(result, url).apply(background, warm)

    suspend fun featured(items: List<SearchResponse>, home: Boolean): List<SearchResponse> {
        val leading = if (home) items.take(PRIORITY_CARDS) else items
        val ready =
            if (home && providerId != "Strip2") leading else leading.map(::cachedSearchPoster)
        if (providerId == "Strip2") {
            val budget = if (home) COVER_NS else DETAIL_MARGIN_NS
            val prepared =
                SearchPosters.prepare(
                    ready,
                    System.nanoTime() + budget,
                    ::repairSearchPoster,
                    ::queuePoster,
                    preserveOrder = true,
                )
            return if (home) prepared + items.drop(leading.size) else prepared
        }
        if (home) ImagePrefetch.warm(ready, priority = true)
        if (source is PosterSource)
            ready
                .asSequence()
                .filterIsInstance<MovieSearchResponse>()
                .filter { it.posterUrl.isNullOrBlank() }
                .take(PRIORITY_CARDS)
                .forEach(::queuePoster)
        return if (home) items else ready
    }
}

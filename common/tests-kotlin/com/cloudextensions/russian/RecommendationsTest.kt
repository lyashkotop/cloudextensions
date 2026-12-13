package com.cloudextensions.russian

import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private const val RELATED_POOL = 30
private const val CARD_TIMEOUT_MS = 2_000L
private const val SLOW_POSTER_MS = 3_000L
private const val FAST_OPEN_MS = 700L
private const val RECOMMENDATIONS_MS = 2000L

internal fun testRecommendations() = runBlocking {
    val base = "https://recommendations.example"
    val related = (1..RELATED_POOL).map { "related-$it" }
    val provider =
        object : MainAPI() {
            override var mainUrl = base

            override suspend fun load(url: String): LoadResponse {
                val id = url.substringAfterLast('/')
                if (id == "slow") awaitCancellation()
                return newMovieLoadResponse("Sample clip", url, TvType.NSFW, url) {
                    if (id.startsWith("candidate-") && id.substringAfter("-").toInt() <= 36)
                        tags = listOf("asmr")
                    when (id) {
                        "open" ->
                            recommendations =
                                (listOf("good", "blocked", "description", "slow", "good", "open") +
                                        related)
                                    .map {
                                        newMovieSearchResponse(
                                            "Related clip",
                                            "$base/$it",
                                            TvType.NSFW,
                                        )
                                    }
                        "sparse" ->
                            recommendations =
                                (1..48).map {
                                    newMovieSearchResponse(
                                        "Clip $it",
                                        "$base/candidate-$it",
                                        TvType.NSFW,
                                    )
                                }
                        "blocked" -> tags = listOf("asmr")
                        "description" -> plot = "Tagged hentai in the description."
                    }
                }
            }
        }
    val api = ReliableProvider(provider)
    repeat(2) {
        val card = withTimeout(CARD_TIMEOUT_MS) { api.load("$base/open") }
        val expected = (listOf("good") + related.take(RECOMMENDATION_LIMIT - 1)).map { "$base/$it" }
        check(card.recommendations.orEmpty().map { it.url } == expected)
    }

    val sparseCard = withTimeout(CARD_TIMEOUT_MS) { api.load("$base/sparse") }
    check(
        sparseCard.recommendations.orEmpty().map { it.url } ==
            (37..48).map { "$base/candidate-$it" }
    )

    fun searchSource(policy: SparseFirstPage? = null) =
        object : MainAPI(), SearchPolicy {
            override val sparseFirstPage = policy
            override var lang = "ru"
            override var mainUrl = base
            override val translateQueries = false

            private fun listing(ids: List<String>) =
                ids.map { id -> newMovieSearchResponse("Sample clip", "$base/$id", TvType.NSFW) }

            override suspend fun search(query: String, page: Int) =
                newSearchResponseList(listing((1..query.toInt()).map { "$query-match-$it" }), false)

            override suspend fun load(url: String) =
                newMovieLoadResponse("Sample clip", url, TvType.NSFW, url) {
                    if (!url.endsWith("/4-match-1")) {
                        recommendations =
                            listing(
                                listOf("1-match-1", "2-match-1", "2-match-2", "similar", "similar")
                            )
                    }
                }
        }
    val sparse = SparseFirstPage(minimum = 8, retryBudgetMs = 4_400L, relatedReserveMs = 4_000L)
    val bdsm = ReliableProvider(searchSource(sparse), "BdsmPorn")
    val regular = searchSource()
    val other = ReliableProvider(regular, "Other")
    fun ids(items: List<com.lagradost.cloudstream3.SearchResponse>) =
        items.map { it.url.substringAfterLast('/') }
    check(bdsm.search("0", 1).items.isEmpty())
    check(
        ids(bdsm.search("2", 1).items) == listOf("2-match-1", "2-match-2", "1-match-1", "similar")
    )
    check(ids(other.search("2", 1).items) == listOf("2-match-1", "2-match-2"))
    check(ids(bdsm.search("3", 1).items) == listOf("3-match-1", "3-match-2", "3-match-3"))
    val withFallback = ReliableProvider(regular, "Semyana")
    withFallback.search("4", 1)
    check(
        ids(withFallback.load("$base/4-match-1").recommendations.orEmpty()) ==
            listOf("4-match-2", "4-match-3", "4-match-4")
    )

    val listedPoster = "$base/poster.jpg"
    val slowPoster =
        object : MainAPI(), PosterSource {
            override suspend fun load(url: String) =
                newMovieLoadResponse("Sample", url, TvType.NSFW, url) { posterUrl = listedPoster }

            override suspend fun resolvePoster(
                url: String,
                poster: String?,
                headers: Map<String, String>,
            ): String {
                delay(SLOW_POSTER_MS)
                return "$base/replacement.jpg"
            }
        }
    val fastCard = withTimeout(FAST_OPEN_MS) { ReliableProvider(slowPoster).load("$base/item") }
    check(fastCard.posterUrl == listedPoster)
}

internal fun testCardOpensFromRunningPrefetch() = runBlocking {
    val poster = File.createTempFile("detail-prefetch", ".png")
    val base = "https://prefetch.example"
    val firstStarted = CompletableDeferred<Unit>()
    val secondStarted = CompletableDeferred<Unit>()
    val finishPrefetch = CompletableDeferred<Unit>()
    val foregroundStarted = CompletableDeferred<Unit>()
    val firstLoads = AtomicInteger()
    val source =
        object : MainAPI(), SearchPolicy, SearchMetadataSource {
            override val translateQueries = false

            override suspend fun search(query: String, page: Int) =
                newSearchResponseList(
                    (1..2).map { id ->
                        newMovieSearchResponse("Listed video", "$base/$id", TvType.NSFW) {
                            posterUrl = poster.toURI().toString()
                        }
                    },
                    false,
                )

            override suspend fun searchMetadata(url: String) =
                VideoDetail("Listed video", null, "", emptyList(), "", null)

            override suspend fun load(url: String): LoadResponse {
                if (url.endsWith("/2")) secondStarted.complete(Unit)
                else if (firstLoads.incrementAndGet() == 1) {
                    firstStarted.complete(Unit)
                    finishPrefetch.await()
                } else {
                    foregroundStarted.complete(Unit)
                    awaitCancellation()
                }
                return newMovieLoadResponse("Full video title", url, TvType.NSFW, url)
            }
        }
    try {
        val api = ReliableProvider(source, "PrefetchFixture")
        check(api.search("video", 1).items.size == 2)
        withTimeout(RECOMMENDATIONS_MS) {
            firstStarted.await()
            secondStarted.await()
            val tapped = async { api.load("$base/1") }
            foregroundStarted.await()
            finishPrefetch.complete(Unit)
            check(tapped.await().name == "Full video title")
        }
    } finally {
        finishPrefetch.complete(Unit)
        poster.delete()
    }
}

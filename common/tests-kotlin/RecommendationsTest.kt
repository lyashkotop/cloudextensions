package com.cloudextensions.russian

import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

internal fun testRecommendations() = runBlocking {
    val base = "https://recommendations.example"
    val related = (1..30).map { "related-$it" }
    val provider = object : MainAPI() {
        override var mainUrl = base
        override suspend fun load(url: String): LoadResponse {
            val id = url.substringAfterLast('/')
            if (id == "slow") delay(3_000)
            return newMovieLoadResponse("Sample clip", url, TvType.NSFW, url) {
                when (id) {
                    "open" -> recommendations =
                        (listOf("good", "blocked", "description", "slow", "good", "open") + related).map {
                            newMovieSearchResponse("Related clip", "$base/$it", TvType.NSFW)
                        }
                    "blocked" -> tags = listOf("asmr")
                    "description" -> plot = "Tagged hentai in the description."
                }
            }
        }
    }
    val api = ReliableProvider(provider)
    repeat(2) {
        val card = withTimeout(2_000) { api.load("$base/open") }
        val expected = (listOf("good", "slow") + related.take(8)).map { "$base/$it" }
        check(card.recommendations.orEmpty().map { it.url } == expected)
    }

    val listedPoster = "$base/poster.jpg"
    val slowPoster = object : MainAPI(), PosterSource {
        override suspend fun load(url: String) = newMovieLoadResponse("Sample", url, TvType.NSFW, url) {
            posterUrl = listedPoster
        }

        override suspend fun resolvePoster(url: String, poster: String?, headers: Map<String, String>): String {
            delay(3_000)
            return "$base/replacement.jpg"
        }
    }
    val fastCard = withTimeout(2_000) { ReliableProvider(slowPoster).load("$base/item") }
    check(fastCard.posterUrl == listedPoster)
}

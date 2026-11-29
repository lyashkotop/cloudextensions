package com.cloudextensions.russian

import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import java.io.File
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject

internal object SearchPosters {
    private const val VISIBLE = 3
    private const val COVER_BUDGET_MS = 900L
    private const val DECODE_BUDGET_MS = 550L

    suspend fun prepare(
        items: List<SearchResponse>,
        deadline: Long,
        repair: suspend (MovieSearchResponse) -> MovieSearchResponse,
        defer: (MovieSearchResponse) -> Unit = {},
    ): List<SearchResponse> {
        val leading = items.take(VISIBLE)
        val missing = leading.withIndex().filter { (_, card) -> card is MovieSearchResponse && !usable(card) }
        val ready = ConcurrentHashMap<Int, MovieSearchResponse>()
        val budget = minOf(COVER_BUDGET_MS, (deadline - System.nanoTime()) / 1_000_000L)
        ImagePrefetch.warm(leading.filter(::usable), priority = true)
        if (missing.isNotEmpty() && budget > 0) withTimeoutOrNull(budget) {
            coroutineScope {
                missing.map { (index, item) -> async {
                    val fixed = repair(item as MovieSearchResponse)
                    if (usable(fixed)) ready[index] = fixed
                } }.awaitAll()
            }
        }
        missing.forEach { (index, item) ->
            if (!ready.containsKey(index)) defer(item as MovieSearchResponse)
        }
        ImagePrefetch.warm(ready.values.toList(), priority = true)
        return if (ready.isEmpty()) items else items.mapIndexed { index, item -> ready[index] ?: item }
    }

    private fun usable(card: SearchResponse): Boolean {
        val url = card.posterUrl?.takeIf(String::isNotBlank) ?: return false
        if (url.startsWith("file:")) return runCatching { File(URI(url)).isFile }.getOrDefault(false)
        return Metadata.imageUrl(card.url, url) != null && !PosterRequests.knownUnavailable(url, card.posterHeaders.orEmpty())
    }

    private suspend fun verify(card: SearchResponse): Boolean {
        val url = card.posterUrl?.takeIf(String::isNotBlank) ?: return false
        val headers = card.posterHeaders.orEmpty()
        if (url.startsWith("file:")) return runCatching { File(URI(url)).isFile }.getOrDefault(false)
        if (Metadata.imageUrl(card.url, url) == null || PosterRequests.knownUnavailable(url, headers)) return false
        if (withTimeoutOrNull(DECODE_BUDGET_MS) { ImagePrefetch.await(url, headers) } == true) return true
        return PosterRequests.available(url, headers, 450L)
    }

    suspend fun repairFromDetail(card: MovieSearchResponse): MovieSearchResponse = withContext(Network.CacheDetail) {
        val document = RequestLimits.optional(650L) {
            Network.page(PageRequest(card.url), card.posterHeaders.orEmpty()["Referer"] ?: card.url)
        } ?: return@withContext card
        val base = document.baseUri()
        if (videoKey(base) != videoKey(card.url)) return@withContext card
        val thumbnail = Metadata.ownVideo(document)?.opt("thumbnailUrl")
        val thumbnails = if (thumbnail is JSONArray) {
            (0 until thumbnail.length()).map { thumbnail.opt(it) }
        } else listOf(thumbnail)
        val structured = thumbnails.mapNotNull {
            when (it) {
                is String -> it
                is JSONObject -> it.optString("url").ifBlank { it.optString("contentUrl") }
                else -> null
            }
        }
        val declared = document.select("meta[property=og:image], meta[name=og:image], video[poster], link[rel=image_src]")
            .map { it.attr("content").ifBlank { it.attr("poster").ifBlank { it.attr("href") } } }
        val candidates = (structured + declared).mapNotNull { Metadata.imageUrl(base, it) }
            .distinct().filterNot { it == card.posterUrl }.take(3)
        coroutineScope {
            candidates.map { image ->
                async {
                    val headers = Network.replacementImageHeaders(image, card.url, card.posterHeaders.orEmpty())
                    card.copy(posterUrl = image, posterHeaders = headers).takeIf { verify(it) }
                }
            }.awaitAll().firstOrNull { it != null } ?: card
        }
    }
}

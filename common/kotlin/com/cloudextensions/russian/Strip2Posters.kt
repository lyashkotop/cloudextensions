package com.cloudextensions.russian

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

private const val REVALIDATE_MS = 1_500L
private const val FETCH_MS = 1_250L
private const val POSTER_CHECK_MS = 450L

/**
 * Covers published for the current Strip2 video. CDN URLs can expire even without a query string.
 */
object Strip2Posters {
    fun published(document: Document): List<String> =
        document
            .select(
                "meta[property=og:image], [itemprop=thumbnailUrl], .file-card img[itemprop=contentUrl], video[poster]"
            )
            .mapNotNull { image ->
                val url =
                    image
                        .attr("content")
                        .ifBlank { image.attr("href") }
                        .ifBlank { image.attr("poster") }
                        .ifBlank { image.attr("src") }
                Metadata.imageUrl(document.baseUri(), url)
            }
            .distinct()

    suspend fun resolve(url: String, poster: String?, headers: Map<String, String>): String? {
        if (poster != null && PosterRequests.available(poster, headers, POSTER_CHECK_MS))
            return poster
        val candidates = mutableSetOf<String>()
        for (revalidate in listOf(false, true)) {
            val request =
                PageRequest(
                    url,
                    headers = if (revalidate) mapOf("Cache-Control" to "no-cache") else emptyMap(),
                )
            val document =
                RequestLimits.optional(if (revalidate) REVALIDATE_MS else FETCH_MS) {
                    Network.page(request, headers["Referer"] ?: url)
                } ?: continue
            val actual =
                document
                    .baseUri()
                    .toHttpUrlOrNull()
                    ?.newBuilder()
                    ?.removeAllQueryParameters("_refresh")
                    ?.build() ?: continue
            if (videoKey(actual.toString()) != videoKey(url)) continue
            for (candidate in published(document)) {
                if (candidate == poster || !candidates.add(candidate)) continue
                val imageHeaders = Network.replacementImageHeaders(candidate, url, headers)
                if (PosterRequests.available(candidate, imageHeaders, POSTER_CHECK_MS))
                    return candidate
            }
        }
        return null
    }
}

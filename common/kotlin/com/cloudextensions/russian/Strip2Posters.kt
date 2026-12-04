package com.cloudextensions.russian

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

/** Covers published for the current Strip2 video. CDN URLs can expire even without a query string. */
object Strip2Posters {
    fun published(document: Document): List<String> =
        document.select("meta[property=og:image], [itemprop=thumbnailUrl], .file-card img[itemprop=contentUrl], video[poster]")
            .mapNotNull { image ->
                val url = image.attr("content").ifBlank { image.attr("href") }
                    .ifBlank { image.attr("poster") }.ifBlank { image.attr("src") }
                Metadata.imageUrl(document.baseUri(), url)
            }.distinct()

    suspend fun resolve(url: String, poster: String?, headers: Map<String, String>): String? {
        if (poster != null && PosterRequests.available(poster, headers, 450)) return poster
        val candidates = mutableSetOf<String>()
        for (revalidate in listOf(false, true)) {
            val request = PageRequest(url, headers = if (revalidate) mapOf("Cache-Control" to "no-cache") else emptyMap())
            val document = RequestLimits.optional(if (revalidate) 1_500 else 1_250) {
                Network.page(request, headers["Referer"] ?: url)
            } ?: continue
            val actual = document.baseUri().toHttpUrlOrNull()?.newBuilder()
                ?.removeAllQueryParameters("_refresh")?.build() ?: continue
            if (videoKey(actual.toString()) != videoKey(url)) continue
            for (candidate in published(document)) {
                if (candidate == poster || !candidates.add(candidate)) continue
                val imageHeaders = Network.replacementImageHeaders(candidate, url, headers)
                if (PosterRequests.available(candidate, imageHeaders, 450)) return candidate
            }
        }
        return null
    }
}

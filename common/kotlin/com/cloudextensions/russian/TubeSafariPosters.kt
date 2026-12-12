package com.cloudextensions.russian

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val IMAGE_GROUP = 3
private const val PROBE_MS = 650L
private const val PAGE_MS = 2700L
private const val ALTERNATE_MS = 2600L

object TubeSafariPosters {
    private val videoId = Regex("""xv([0-9]+)""")
    private val thumbnails = Regex("""\bhtml5player\.setThumbUrl(169)?\(\s*(['"])([^'"]+)\2\s*\)""")

    fun embedPosterUrls(page: org.jsoup.nodes.Document): List<String> =
        page
            .select("script")
            .flatMap { script ->
                thumbnails
                    .findAll(script.data())
                    .mapNotNull { match ->
                        val image =
                            Metadata.imageUrl(page.baseUri(), match.groupValues[IMAGE_GROUP])
                                ?: return@mapNotNull null
                        (match.groupValues[1].isNotEmpty()) to image
                    }
                    .toList()
            }
            .sortedByDescending { it.first }
            .map { it.second }
            .distinct()

    suspend fun resolve(url: String, poster: String?, headers: Map<String, String>): String? {
        val page = url.toHttpUrlOrNull() ?: return poster
        if (page.host.removePrefix("www.") != "tubesafari.com" || page.encodedPath != "/video")
            return poster
        val id =
            videoId.matchEntire(page.queryParameter("id").orEmpty())?.groupValues?.get(1)
                ?: return poster
        if (poster != null) {
            val image = poster.toHttpUrlOrNull() ?: return poster
            if (
                !image.host.endsWith(".xvideos-cdn.com") ||
                    !image.encodedPath.startsWith("/videos/thumbs")
            )
                return poster
            if (PosterRequests.check(poster, headers, PROBE_MS) == true) return poster
        }

        // Older listing URLs can fail while the same video's embed still serves a current
        // thumbnail.
        val embed =
            RequestLimits.optional(PAGE_MS) {
                Network.page(PageRequest("https://www.xvideos.com/embedframe/$id"), url)
            } ?: return poster
        return coroutineScope {
            val checks =
                embedPosterUrls(embed).map { image ->
                    async {
                        image.takeIf {
                            PosterRequests.available(
                                it,
                                Network.replacementImageHeaders(it, url, headers),
                                ALTERNATE_MS,
                            )
                        }
                    }
                }
            try {
                checks.firstNotNullOfOrNull { it.await() }
            } finally {
                checks.forEach { it.cancel() }
            }
        } ?: poster
    }
}

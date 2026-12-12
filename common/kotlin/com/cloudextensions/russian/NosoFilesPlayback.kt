package com.cloudextensions.russian

import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.getQualityFromName
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

private const val PROBE_LIMIT = 4
private const val RETRY_TIMEOUT_MS = 5000L

/** Replays the sources published by the shared DarknessPorn and PunishWorld player. */
object NosoFilesPlayback {
    private val refresh = mapOf("Cache-Control" to "no-cache")

    private fun HttpUrl.root() =
        newBuilder().encodedPath("/").query(null).fragment(null).build().toString()

    private fun sources(page: Document): List<Playback.Source> {
        val player = page.selectFirst("video#video-placeholder") ?: return emptyList()
        val entries = player.select("source[src], source[data-src]") + player
        val sources =
            entries.mapNotNull { element ->
                val raw = element.attr("src").ifBlank { element.attr("data-src") }
                val url = absolute(page.baseUri(), raw) ?: return@mapNotNull null
                val label = element.attr("label").ifBlank { element.attr("title") }
                Playback.Source(url, label)
            }
        val alternate = absolute(page.baseUri(), Metadata.ownVideo(page)?.optString("contentUrl"))
        return (sources + listOfNotNull(alternate?.let { Playback.Source(it) })).distinctBy {
            it.url
        }
    }

    suspend fun links(
        name: String,
        origin: String,
        url: String,
        subtitles: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val page =
            withContext(Network.OpeningDetail + Network.CacheDetail) {
                Network.page(PageRequest(url), origin.trimEnd('/') + "/")
            }
        if (sources(page).isEmpty())
            return Playback.linksFromPage(name, origin, url, page, emptyList(), subtitles, callback)
        val attempted = mutableSetOf<String>()
        val errors = mutableListOf<Int>()
        val resultsLock = Mutex()

        suspend fun publish(document: Document): Boolean = coroutineScope {
            val root = document.baseUri().toHttpUrlOrNull()?.root() ?: return@coroutineScope false
            return@coroutineScope sources(document)
                .asSequence()
                .filter { attempted.add(it.url) }
                .take(PROBE_LIMIT)
                .map { source ->
                    async {
                        val referer =
                            if (source.url.toHttpUrlOrNull()?.root() == root) document.baseUri()
                            else root
                        val headers =
                            Network.headers(referer) + ("Origin" to root.removeSuffix("/"))
                        val result = MediaRequests.probe(source.url, referer, headers)
                        val link =
                            newExtractorLink(
                                name,
                                listOfNotNull(name, source.label).joinToString(" "),
                                source.url,
                                Playback.streamType(result?.url ?: source.url, result?.mime),
                            ) {
                                this.referer = referer
                                this.headers = headers
                                quality = getQualityFromName(source.label)
                            }
                        resultsLock.withLock {
                            when (val status = result?.status) {
                                null -> Unit
                                in HttpStatus.OK..HttpStatus.SUCCESS_END -> callback(link)
                                else -> errors += status
                            }
                        }
                        result?.status?.let { it in HttpStatus.OK..HttpStatus.SUCCESS_END } == true
                    }
                }
                .toList()
                .awaitAll()
                .any { it }
        }

        if (publish(page)) return true
        val base = page.baseUri().toHttpUrlOrNull()
        val embed =
            absolute(page.baseUri(), Metadata.ownVideo(page)?.optString("embedUrl"))
                ?.toHttpUrlOrNull()
        if (
            embed != null && embed.root() == base?.root() && embed.encodedPath.startsWith("/embed/")
        ) {
            val player =
                RequestLimits.optional(RETRY_TIMEOUT_MS) {
                    Network.page(PageRequest(embed.toString(), headers = refresh), page.baseUri())
                }
            if (player != null && publish(player)) return true
        }
        if (
            errors.any {
                it in
                    setOf(
                        HttpStatus.UNAUTHORIZED,
                        HttpStatus.FORBIDDEN,
                        HttpStatus.NOT_FOUND,
                        HttpStatus.GONE,
                    )
            }
        ) {
            val current =
                RequestLimits.optional(RETRY_TIMEOUT_MS) {
                    Network.page(PageRequest(url, headers = refresh), origin)
                }
            if (current != null && publish(current)) return true
        }
        errors
            .firstOrNull { it == HttpStatus.FORBIDDEN || it == HttpStatus.UNAUTHORIZED }
            ?.let { throw Playback.mediaError(it) }
        errors.firstOrNull()?.let { throw Playback.mediaError(it) }
        throw ErrorLoadingException("Сервер видео не ответил")
    }
}

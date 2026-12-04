package com.example.tubesafari

import com.cloudextensions.russian.EmbeddedPlayers
import com.cloudextensions.russian.Metadata
import com.cloudextensions.russian.Network
import com.cloudextensions.russian.PageRequest
import com.cloudextensions.russian.Playback
import com.cloudextensions.russian.VideoDetail
import com.lagradost.cloudstream3.ErrorLoadingException
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document

internal class TxxxVideo private constructor(private val id: String) {
    val playerUrl = "$ORIGIN/embed/$id/"

    suspend fun metadata(): VideoDetail {
        val number = id.toLong()
        val bucket = "${number / 1_000_000 * 1_000_000}/${number / 1_000 * 1_000}"
        val raw = Network.page(PageRequest("$ORIGIN/api/json/video/86400/$bucket/$id.json"), playerUrl)
        val video = JSONObject(raw.wholeText()).optJSONObject("video")
            ?.takeIf { it.optString("video_id") == id }
            ?: throw ErrorLoadingException("Оригинал видео не подтверждён")
        if (video.optString("is_private") == "1" || video.optString("status_id") != "1") {
            throw ErrorLoadingException("Видео удалено или недоступно")
        }
        val title = video.optString("title").takeIf(Metadata::usableDetailTitle)
            ?: throw ErrorLoadingException("Оригинал видео не подтверждён")
        val tags = listOf("categories", "tags").flatMap { field ->
            val values = video.optJSONObject(field) ?: return@flatMap emptyList()
            values.keys().asSequence().mapNotNull { key ->
                val tag = values.optJSONObject(key) ?: return@mapNotNull null
                Metadata.tag(tag.optString("title").ifBlank { tag.optString("name") })
            }.toList()
        }.distinctBy(String::lowercase)
        return VideoDetail(
            title, Metadata.imageUrl(playerUrl, video.optString("thumbsrc")),
            Metadata.description(video.optString("description"), title),
            tags, Metadata.timing(video.optString("duration")), null,
        )
    }

    suspend fun sources(): List<Playback.Source> {
        val endpoint = ORIGIN.toHttpUrl().newBuilder().encodedPath("/api/videofile.php")
            .addQueryParameter("video_id", id).addQueryParameter("lifetime", "8640000").build()
        val raw = Network.page(PageRequest(endpoint.toString()), playerUrl)
        val files = JSONArray(raw.wholeText())
        return (0 until files.length()).mapNotNull { index ->
            val file = files.optJSONObject(index) ?: return@mapNotNull null
            if (file.optString("format") == "_tr.mp4") return@mapNotNull null
            val path = EmbeddedPlayers.decodeAb(file.optString("video_url")) ?: return@mapNotNull null
            val url = endpoint.resolve(path)?.takeIf {
                it.isHttps && it.host == endpoint.host && it.encodedPath.startsWith("/get_file/")
            } ?: return@mapNotNull null
            Playback.Source(url.toString())
        }.distinctBy { it.url }
    }

    companion object {
        private const val ORIGIN = "https://txxx.com"
        private val hosts = setOf("videotxxx.com", "txxx.com", "txxx.me")
        private val embedPath = Regex("""^/embed/([0-9]{1,18})/?$""")

        fun from(page: Document): TxxxVideo? {
            val frame = page.selectFirst("iframe#video2") ?: return null
            val address = frame.absUrl("data-src").ifBlank { frame.absUrl("src") }.toHttpUrlOrNull() ?: return null
            if (!address.isHttps || address.host.removePrefix("www.") !in hosts) return null
            val id = embedPath.matchEntire(address.encodedPath)?.groupValues?.get(1) ?: return null
            val listedId = page.baseUri().toHttpUrlOrNull()?.queryParameter("id")
            if (listedId?.startsWith("txxx_") == true && listedId != "txxx_$id") return null
            return TxxxVideo(id)
        }
    }
}

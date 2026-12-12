package com.cloudextensions.russian

import org.json.JSONObject
import org.jsoup.nodes.Document

private const val RELATED_MS = 850L

/** AbXXX metadata used by the TubeBDSM aggregator. */
object AbxxxMetadata {
    suspend fun enrich(page: Document, includeRelated: Boolean): Document {
        val id = EmbeddedPlayers.abId(page) ?: return page
        val origin = EmbeddedPlayers.abOrigin(page) ?: return page
        val number = id.toLongOrNull() ?: return page
        val bucket = KvsUrls.videoBucket(number)
        val raw =
            Network.page(
                    PageRequest("$origin/api/json/video/86400/$bucket/$id.json"),
                    page.baseUri(),
                )
                .wholeText()
        val video = JSONObject(raw).optJSONObject("video") ?: return page
        if (video.optString("video_id") != id) return page
        if (
            video.optString("is_private") == "1" ||
                video.optString("status_id").let { it.isNotBlank() && it != "1" }
        ) {
            return page.clone().apply { attr("data-partner-video-unavailable", "true") }
        }
        val result = page.clone()
        result.body().appendElement("h1").text(video.optString("title"))
        result
            .body()
            .appendElement("div")
            .addClass("video-desc")
            .text(video.optString("description"))
        result
            .head()
            .appendElement("meta")
            .attr("itemprop", "duration")
            .attr("content", video.optString("duration"))
        result
            .head()
            .appendElement("meta")
            .attr("property", "og:image")
            .attr("content", video.optString("thumbsrc"))
        val tags = result.body().appendElement("div").addClass("video-tags")
        for (field in listOf("categories", "tags")) {
            val values = video.optJSONObject(field) ?: continue
            for (key in values.keys()) {
                val entry = values.optJSONObject(key) ?: continue
                val label = entry.optString("title").ifBlank { entry.optString("name") }
                Metadata.tag(label)?.let { tags.appendElement("a").text(it) }
            }
        }
        if (!includeRelated) return result
        RequestLimits.optional(RELATED_MS) {
            val related =
                Network.page(
                        PageRequest(
                            "$origin/api/json/videos_related2/432000/20/$bucket/$id.all.1.json"
                        ),
                        page.baseUri(),
                    )
                    .wholeText()
            val videos = JSONObject(related).optJSONArray("videos") ?: return@optional
            val box = result.body().appendElement("div").addClass("RelatedVideos")
            for (i in 0 until videos.length()) {
                val item = videos.optJSONObject(i) ?: continue
                val target = item.optString("video_id")
                val dir = item.optString("dir")
                if (!target.matches(Regex("\\d+")) || dir.isBlank()) continue
                val a =
                    box.appendElement("a")
                        .attr("href", "$origin/video/$target/$dir/")
                        .attr("title", item.optString("title"))
                a.appendElement("img").attr("src", item.optString("scr"))
                a.appendElement("span").addClass("title").text(item.optString("title"))
            }
        }
        return result
    }
}

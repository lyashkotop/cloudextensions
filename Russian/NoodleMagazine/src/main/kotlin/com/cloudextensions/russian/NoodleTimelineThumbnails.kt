package com.cloudextensions.russian

import android.graphics.Bitmap
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import java.io.ByteArrayOutputStream
import okhttp3.OkHttpClient
import okhttp3.Request

/** The site's published thumbnails from the start of the player timeline. */
internal object NoodleTimelineThumbnails {
    private val openingTime = Regex("""(?:00:)?00:0[0-9][.,][0-9]{3}""")
    private val coordinates = Regex("""xywh=(\d{1,4}),(\d{1,4}),(\d{1,3}),(\d{1,3})""")

    suspend fun save(
        video: String, track: String, headers: Map<String, String>, client: OkHttpClient,
        imageSources: (String) -> List<String>,
    ): String? {
        val request = Request.Builder().url(track).header("Referer", video)
            .header("User-Agent", Network.USER_AGENT).build()
        val vtt = Network.read(request, client) { response ->
            if (!response.isSuccessful) return@read null
            val body = response.body?.source() ?: return@read null
            if (body.request(256_001L)) null else body.readUtf8()
        } ?: return null
        if (!vtt.trimStart('\uFEFF').startsWith("WEBVTT")) return null

        // Use the first published sprite only. Its first cells belong to the opening of the video.
        val frames = vtt.lineSequence().takeWhile { line ->
            val start = line.substringBefore(" --> ")
            !line.contains(" --> ") || openingTime.matches(start.trim())
        }.mapNotNull { line ->
            Metadata.imageUrl(track, line.trim().takeIf { "#xywh=" in it })
        }.take(3).toList()
        val sheet = frames.firstOrNull()?.substringBeforeLast('#') ?: return null
        for (candidate in imageSources(sheet)) {
            val imageRequest = Request.Builder().url(candidate)
            Network.replacementImageHeaders(candidate, video, headers).forEach { (name, value) ->
                imageRequest.header(name, value)
            }
            val bytes = RequestLimits.optional(1950) {
                Network.read(imageRequest.build(), client) { response ->
                    if (!response.isSuccessful) return@read null
                    val body = response.body?.source() ?: return@read null
                    if (body.request(2_097_153L)) null else body.readByteArray()
                }
            } ?: continue
            @Suppress("DEPRECATION")
            val decoder = BitmapRegionDecoder.newInstance(bytes, 0, bytes.size, false) ?: continue
            try {
                for (frame in frames.filter { it.substringBeforeLast('#') == sheet }) {
                    val box = coordinates.matchEntire(frame.substringAfterLast('#'))
                        ?.groupValues?.drop(1)?.map(String::toInt) ?: continue
                    val (x, y, width, height) = box
                    if (width < 96 || height < 64 || x + width > decoder.width || y + height > decoder.height) continue
                    val bitmap = decoder.decodeRegion(Rect(x, y, x + width, y + height), null) ?: continue
                    try {
                        if (with(NoodleCoverCache) { bitmap.usableAsCover() }) {
                            val output = ByteArrayOutputStream()
                            if (bitmap.compress(Bitmap.CompressFormat.JPEG, 88, output)) {
                                NoodleCoverCache.saveCover(video, output.toByteArray(), thumbnail = true)
                                NoodleCoverCache.cached(video, home = true)?.let { return it }
                            }
                        }
                    } finally {
                        bitmap.recycle()
                    }
                }
            } finally {
                decoder.recycle()
            }
        }
        return null
    }
}

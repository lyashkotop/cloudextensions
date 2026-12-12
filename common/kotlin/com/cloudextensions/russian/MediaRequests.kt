package com.cloudextensions.russian

import com.lagradost.cloudstream3.app
import java.util.concurrent.TimeUnit
import okhttp3.Request
import okhttp3.Response

private const val PROBE_MS = 3500L
private const val CALL_SECONDS = 3L
private const val PREFIX_BYTES = 32L
private const val TYPE_HEX_OFFSET = 8

/** A small, cancellable request checks the actual response without downloading a media file. */
internal object MediaRequests {
    data class Result(val status: Int, val url: String, val mime: String?)

    suspend fun probe(url: String, referer: String, headers: Map<String, String>): Result? =
        RequestLimits.optional(PROBE_MS) {
            val client =
                app.baseClient.newBuilder().callTimeout(CALL_SECONDS, TimeUnit.SECONDS).build()
            val request = Request.Builder().url(url)
            if (referer.isNotBlank()) request.header("Referer", referer)
            headers.forEach { (key, value) -> request.header(key, value) }
            val result =
                Network.read(request.header("Range", "bytes=0-31").build(), client, ::result)
            // A server can support normal media requests while rejecting byte ranges.
            if (result.status == HttpStatus.RANGE_NOT_SATISFIABLE) {
                Network.read(request.removeHeader("Range").build(), client, ::result)
            } else result
        }

    private fun result(response: Response): Result {
        val url = response.request.url.toString()
        val mime = response.header("Content-Type")?.substringBefore(';')?.trim()?.lowercase()
        if (!response.isSuccessful) return Result(response.code, url, mime)
        if (
            mime == "text/html" || mime == "application/json" || mime?.startsWith("image/") == true
        ) {
            return Result(HttpStatus.UNSUPPORTED_MEDIA, url, mime)
        }
        if (
            mime?.startsWith("video/") == true ||
                mime?.startsWith("audio/") == true ||
                mime?.contains("mpegurl") == true ||
                mime == "application/dash+xml"
        ) {
            return Result(response.code, url, mime)
        }
        val body = response.body?.source() ?: return Result(HttpStatus.UNSUPPORTED_MEDIA, url, mime)
        body.request(PREFIX_BYTES)
        val prefix = body.buffer.readByteString(minOf(PREFIX_BYTES, body.buffer.size))
        val text = prefix.utf8().trimStart('\uFEFF').trimStart()
        val hex = prefix.hex()
        val format =
            when {
                text.startsWith("#EXTM3U") -> "application/vnd.apple.mpegurl"
                text.startsWith("<MPD") ||
                    text.startsWith("<?xml") && url.substringBefore('?').endsWith(".mpd") ->
                    "application/dash+xml"
                hex.drop(TYPE_HEX_OFFSET).startsWith("66747970") ||
                    hex.startsWith("1a45dfa3") ||
                    hex.startsWith("464c56") ||
                    hex.startsWith("000001ba") -> "video/unknown"
                else -> return Result(HttpStatus.UNSUPPORTED_MEDIA, url, mime)
            }
        return Result(response.code, url, format)
    }
}

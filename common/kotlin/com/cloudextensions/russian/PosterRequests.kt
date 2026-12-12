package com.cloudextensions.russian

import com.lagradost.cloudstream3.app
import java.util.Collections
import java.util.concurrent.TimeUnit
import okhttp3.Request
import okhttp3.Response

private const val DEFAULT_POSTER_MS = 3500L
private const val CHECK_CACHE_SIZE = 512
private const val VALID_TTL_SECONDS = 120L
private const val INVALID_TTL_SECONDS = 30L
private const val PREFIX_BYTES = 16L
private const val WEBP_OFFSET = 8
private const val BOX_TYPE_OFFSET = 4
private const val BOX_TYPE_LENGTH = 8

interface PosterSource {
    val posterTimeoutMs: Long
        get() = DEFAULT_POSTER_MS

    val reuseConfirmedPosters: Boolean
        get() = false

    suspend fun resolvePoster(url: String, poster: String?, headers: Map<String, String>): String?

    suspend fun resolveHomePoster(
        url: String,
        poster: String?,
        headers: Map<String, String>,
    ): String? = resolvePoster(url, poster, headers)
}

object PosterRequests {
    private data class ImageCheck(val url: String, val headers: Map<String, String>)

    private data class Checked(val available: Boolean, val expires: Long)

    private val checked =
        Collections.synchronizedMap(BoundedMap<ImageCheck, Checked>(CHECK_CACHE_SIZE))

    suspend fun available(url: String, headers: Map<String, String>, timeoutMs: Long): Boolean =
        check(url, headers, timeoutMs) == true

    fun confirmed(url: String, headers: Map<String, String>): Boolean =
        cached(ImageCheck(url, headers)) == true

    fun decoded(url: String, headers: Map<String, String>) {
        checked[ImageCheck(url, headers)] =
            Checked(true, System.nanoTime() + TimeUnit.SECONDS.toNanos(VALID_TTL_SECONDS))
    }

    fun knownUnavailable(url: String, headers: Map<String, String>): Boolean =
        cached(ImageCheck(url, headers)) == false

    private fun cached(key: ImageCheck): Boolean? =
        checked[key]?.takeIf { System.nanoTime() < it.expires }?.available

    /** A timeout or a temporary CDN failure leaves the image's availability unknown. */
    suspend fun check(url: String, headers: Map<String, String>, timeoutMs: Long): Boolean? {
        val key = ImageCheck(url, headers.toMap())
        cached(key)?.let {
            return it
        }
        return RequestLimits.optional(timeoutMs) {
            val request = Request.Builder().url(url)
            key.headers.forEach { (name, value) -> request.header(name, value) }
            request.header("Range", "bytes=0-15")
            val client = app.baseClient
            fun inspect(response: Response): Boolean? {
                val available =
                    when {
                        response.isSuccessful -> isImage(response)
                        response.code == HttpStatus.REQUEST_TIMEOUT ||
                            response.code == HttpStatus.RANGE_NOT_SATISFIABLE ||
                            response.code == HttpStatus.TOO_MANY_REQUESTS ||
                            response.code >= HttpStatus.SERVER_ERROR -> null
                        else -> false
                    }
                if (
                    available != null &&
                        (response.isSuccessful ||
                            response.code in listOf(HttpStatus.NOT_FOUND, HttpStatus.GONE))
                ) {
                    val ttl =
                        TimeUnit.SECONDS.toNanos(
                            if (available) VALID_TTL_SECONDS else INVALID_TTL_SECONDS
                        )
                    checked[key] = Checked(available, System.nanoTime() + ttl)
                }
                return available
            }
            val (code, available) = Network.read(request.build(), client) { it.code to inspect(it) }
            if (code == HttpStatus.RANGE_NOT_SATISFIABLE) {
                Network.read(request.removeHeader("Range").build(), client, ::inspect)
            } else {
                available
            }
        }
    }

    private fun isImage(response: Response): Boolean {
        val mime = response.header("Content-Type").orEmpty()
        if (
            mime.isNotBlank() &&
                !mime.startsWith("image/", true) &&
                !mime.startsWith("application/octet-stream", true)
        )
            return false
        val source = response.body?.source() ?: return false
        source.request(PREFIX_BYTES)
        val prefix = source.buffer.readByteString(minOf(PREFIX_BYTES, source.buffer.size))
        val hex = prefix.hex()
        val text = prefix.utf8()
        return hex.startsWith("ffd8ff") ||
            hex.startsWith("89504e470d0a1a0a") ||
            text.startsWith("GIF8") ||
            (text.startsWith("RIFF") && text.drop(WEBP_OFFSET).startsWith("WEBP")) ||
            text.startsWith("BM") ||
            hex.startsWith("49492a00") ||
            hex.startsWith("4d4d002a") ||
            text.drop(BOX_TYPE_OFFSET).take(BOX_TYPE_LENGTH) in
                setOf("ftypavif", "ftypavis", "ftypheic", "ftypmif1")
    }
}

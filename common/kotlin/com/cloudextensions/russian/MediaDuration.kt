package com.cloudextensions.russian

import com.lagradost.cloudstream3.app
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import okhttp3.Request

private const val TYPE_OFFSET = 4
private const val EXTENDED_HEADER_BYTES = 16
private const val BOX_HEADER_BYTES = 8
private const val MIN_CLOCK_BYTES = 20
private const val SCALE_OFFSET_V1 = 20
private const val SCALE_OFFSET_V0 = 12
private const val CLOCK_BYTES_V1 = 12
private const val SCALE_BYTES = 4
private const val UINT_MASK = 0xffffffffL
private const val DURATION_MS = 2700L

/** Reads the movie clock from the MP4 container with a pair of bounded HTTP range requests. */
object MediaDuration {
    private const val RANGE_BYTES = 16_384
    private const val FTYP = 0x66747970
    private const val MOOV = 0x6d6f6f76
    private const val MVHD = 0x6d766864

    internal data class Atom(val kind: Int, val size: Long, val header: Int)

    internal fun atom(data: ByteBuffer, start: Int): Atom? {
        if (start < 0 || start > data.limit() - BOX_HEADER_BYTES) return null
        val kind = data.getInt(start + TYPE_OFFSET)
        val shortSize = data.getInt(start).toLong() and UINT_MASK
        val extended = shortSize == 1L
        val header = if (extended) EXTENDED_HEADER_BYTES else BOX_HEADER_BYTES
        if (start > data.limit() - header) return null
        val bytes = if (extended) data.getLong(start + BOX_HEADER_BYTES) else shortSize
        return Atom(kind, bytes, header).takeIf { bytes >= header }
    }

    private fun clock(data: ByteBuffer, start: Int, end: Int): String? {
        var child = start
        while (child < end) {
            val box = atom(data, child) ?: break
            if (box.kind == MVHD) {
                val payload = child + box.header
                val available = minOf(box.size - box.header, (end - payload).toLong())
                return readClock(data, payload, available)
            }
            if (box.size > end - child) break
            child += box.size.toInt()
        }
        return null
    }

    private fun readClock(data: ByteBuffer, payload: Int, available: Long): String? {
        if (available < MIN_CLOCK_BYTES) return null
        return when (data.get(payload).toInt()) {
            0 -> duration(data, payload + SCALE_OFFSET_V0, extended = false)
            1 -> if (available >= SCALE_OFFSET_V1 + CLOCK_BYTES_V1)
                duration(data, payload + SCALE_OFFSET_V1, extended = true) else null
            else -> null
        }
    }

    private fun duration(data: ByteBuffer, scaleAt: Int, extended: Boolean): String? {
        val scale = data.getInt(scaleAt).toLong() and UINT_MASK
        val ticks = if (extended) data.getLong(scaleAt + SCALE_BYTES)
            else data.getInt(scaleAt + SCALE_BYTES).toLong() and UINT_MASK
        return when {
            scale == 0L || ticks <= 0 -> null
            !extended && ticks == UINT_MASK -> null
            else -> (ticks / scale).takeIf { it > 0 }?.toString()
        }
    }

    private suspend fun range(url: String, referer: String, offset: Long): ByteArray? {
        val request =
            Request.Builder()
                .url(url)
                .header("Referer", referer)
                .header("User-Agent", Network.USER_AGENT)
                .header("Accept-Encoding", "identity")
                .header("Range", "bytes=$offset-${offset + RANGE_BYTES - 1}")
                .build()
        val client = app.baseClient.newBuilder().callTimeout(2, TimeUnit.SECONDS).build()
        return Network.read(request, client) { response ->
            val valid =
                if (response.code == HttpStatus.PARTIAL_CONTENT) {
                    response
                        .header("Content-Range")
                        ?.substringAfter("bytes ")
                        ?.substringBefore('-')
                        ?.toLongOrNull() == offset
                } else response.code == HttpStatus.OK && offset == 0L
            if (!valid) return@read null
            val input = response.body?.source() ?: return@read null
            input.request(RANGE_BYTES.toLong())
            input.buffer.readByteArray(minOf(RANGE_BYTES.toLong(), input.buffer.size))
        }
    }

    suspend fun fromMp4(url: String?, referer: String): String? {
        if (url.isNullOrBlank() || !url.startsWith("https://")) return null
        return RequestLimits.optional(DURATION_MS) {
            var offset = 0L
            repeat(2) {
                val bytes = range(url, referer, offset) ?: return@optional null
                val data = ByteBuffer.wrap(bytes)
                if (offset == 0L && atom(data, 0)?.kind != FTYP) return@optional null
                var position = 0
                while (position < data.limit()) {
                    val box = atom(data, position) ?: return@optional null
                    if (box.kind == MOOV) {
                        val end =
                            position + minOf(box.size, (data.limit() - position).toLong()).toInt()
                        return@optional clock(data, position + box.header, end)
                    }
                    if (box.size >= data.limit() - position) {
                        if (box.size > Long.MAX_VALUE - offset - position - RANGE_BYTES)
                            return@optional null
                        offset += position + box.size
                        break
                    }
                    position += box.size.toInt()
                }
            }
            null
        }
    }
}

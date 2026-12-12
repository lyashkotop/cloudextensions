package com.cloudextensions.russian

private const val MIN_HEX_LENGTH = 12
private const val HEX_BASE = 16
private const val MAX_ALGORITHM = 7
private const val BYTE_SHIFT = 8
private const val THIRD_SEED_BYTE = 3
private const val WORD_SHIFT = 16
private const val LAST_SEED_BYTE = 4
private const val HIGH_SHIFT = 24
private const val LCG_FACTOR = 1664525
private const val LCG_INCREMENT = 0x3c6ef35f
private const val XOR_LEFT = 13
private const val XOR_RIGHT = 17
private const val XOR_FINAL = 5
private const val MURMUR_ID = 3
private const val MURMUR_CENTER = 13
private const val MURMUR_BOUNDARY = 16
private const val ROTATE_ID = 4
private const val ROTATE_INCREMENT = 0x6d2b79f5
private const val ROTATE_LEFT = 7
private const val ROTATE_RIGHT = 25
private const val ROTATE_MIX = 11
private const val ROTATE_FACTOR = 0x27d4eb2d
private const val ADDITIVE_ID = 5
private const val ADDITIVE_LEFT = 7
private const val ADDITIVE_RIGHT = 9
private const val ADDITIVE_FINAL = 8
private const val PCG_ID = 6
private const val PCG_FACTOR = 0x2c9277b5
private const val PCG_XOR = 18
private const val PCG_SHIFT = 27
private const val SHIFT_MASK = 31
private const val FINAL_LEFT = 5
private const val FINAL_FACTOR = 0x7feb352d
private const val FINAL_RIGHT = 15
private const val BYTE_MASK = 255
private const val HEADER_LENGTH = 5
private const val SCHEME_LENGTH = 3

/** Public URL obfuscation used by the source's xplayer-mobile.js; this is not media DRM. */
object PlayerUrls {
    private fun hex(value: String): String? {
        if (
            value.length < MIN_HEX_LENGTH ||
                value.length % 2 != 0 ||
                !value.matches(Regex("[0-9a-fA-F]+"))
        )
            return null
        val bytes = value.chunked(2).map { it.toInt(HEX_BASE) }
        val algorithm = bytes[0]
        if (algorithm !in 1..MAX_ALGORITHM) return null
        var state =
            bytes[1] or
                (bytes[2] shl BYTE_SHIFT) or
                (bytes[THIRD_SEED_BYTE] shl WORD_SHIFT) or
                (bytes[LAST_SEED_BYTE] shl HIGH_SHIFT)
        fun next(): Int {
            val mixed =
                when (algorithm) {
                    1 -> {
                        state = state * LCG_FACTOR + LCG_INCREMENT
                        state
                    }
                    2 -> {
                        state = state xor (state shl XOR_LEFT)
                        state = state xor (state ushr XOR_RIGHT)
                        state = state xor (state shl XOR_FINAL)
                        state
                    }
                    MURMUR_ID -> {
                        state += 0x9e3779b9.toInt()
                        var n = state xor (state ushr MURMUR_BOUNDARY)
                        n *= 0x85ebca77.toInt()
                        n = n xor (n ushr MURMUR_CENTER)
                        n *= 0xc2b2ae3d.toInt()
                        n xor (n ushr MURMUR_BOUNDARY)
                    }
                    ROTATE_ID -> {
                        state += ROTATE_INCREMENT
                        var n = (state shl ROTATE_LEFT) or (state ushr ROTATE_RIGHT)
                        n += 0x9e3779b9.toInt()
                        n = n xor (n ushr ROTATE_MIX)
                        n * ROTATE_FACTOR
                    }
                    ADDITIVE_ID -> {
                        state = state xor (state shl ADDITIVE_LEFT)
                        state = state xor (state ushr ADDITIVE_RIGHT)
                        state = state xor (state shl ADDITIVE_FINAL)
                        state += 0xa5a5a5a5.toInt()
                        state
                    }
                    PCG_ID -> {
                        state = state * PCG_FACTOR + 0xac564b05.toInt()
                        (state xor (state ushr PCG_XOR)) ushr
                            ((state ushr PCG_SHIFT) and SHIFT_MASK)
                    }
                    else -> {
                        state += 0x9e3779b9.toInt()
                        var n = state xor (state shl FINAL_LEFT)
                        n *= FINAL_FACTOR
                        n = n xor (n ushr FINAL_RIGHT)
                        n * 0x846ca68b.toInt()
                    }
                }
            return mixed and BYTE_MASK
        }
        val text =
            String(
                bytes.drop(HEADER_LENGTH).map { (it xor next()).toByte() }.toByteArray(),
                Charsets.UTF_8,
            )
        return text.takeIf { it.isNotEmpty() && it.all { c -> c in ' '..'~' } }
    }

    fun decode(value: String): String {
        hex(value)?.let {
            return it
        }
        val start =
            value.indexOf('/', value.indexOf("://").takeIf { it >= 0 }?.plus(SCHEME_LENGTH) ?: 0) +
                1
        if (start <= 0 || start >= value.length) return value
        val end =
            listOf(value.indexOf('/', start), value.indexOf(',', start))
                .filter { it >= 0 }
                .minOrNull() ?: return value
        val token = hex(value.substring(start, end)) ?: return value
        return value.substring(0, start) + token + value.substring(end)
    }
}

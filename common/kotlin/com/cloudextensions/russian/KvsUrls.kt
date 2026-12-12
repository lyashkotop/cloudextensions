// Adapted from ByAyzen KtPlayerExtractor; upstream provenance: imports/remaining-kotlin.
package com.cloudextensions.russian

import kotlin.math.abs

private const val SCHEME_SEPARATOR_SIZE = 3
private const val MIN_SEGMENTS = 4
private const val HASH_INDEX = 3
private const val HASH_LENGTH = 32
private const val LICENSE_FACTOR = 4
private const val DIGIT_WINDOW = 4
private const val DECIMAL_BASE = 10

/** Decode only the source player URL using its declared license; never invent media URLs. */
object KvsUrls {
    private const val DIRECTORY_SIZE = 1_000L
    private const val GROUP_SIZE = DIRECTORY_SIZE * DIRECTORY_SIZE

    fun videoBucket(id: Long): String {
        val group = id / GROUP_SIZE * GROUP_SIZE
        val directory = id / DIRECTORY_SIZE * DIRECTORY_SIZE
        return "$group/$directory"
    }

    fun decode(url: String, license: String?): String? {
        if (!url.startsWith("function/0/")) return url

        val raw = url.removePrefix("function/0/")
        val token = licenseToken(license.orEmpty())
        if (token.size < HASH_LENGTH) {
            return null
        }

        val schemeEnd = raw.indexOf("://")
        val hostEnd =
            when {
                raw.startsWith("/get_file/") -> 0
                schemeEnd >= 0 -> raw.indexOf('/', schemeEnd + SCHEME_SEPARATOR_SIZE)
                else -> -1
            }
        if (hostEnd < 0) return null

        val rest = raw.substring(hostEnd)
        val path = rest.substringBefore("?")
        val parts = path.split("/").toMutableList()
        if (parts.size < MIN_SEGMENTS || parts[HASH_INDEX].length < HASH_LENGTH) return null

        val hash = parts[HASH_INDEX].take(HASH_LENGTH)
        val indices = IntArray(HASH_LENGTH) { it }
        var accum = 0

        for (source in HASH_LENGTH - 1 downTo 0) {
            accum += token[source]
            val target = (source + accum) % HASH_LENGTH
            val swap = indices[source]
            indices[source] = indices[target]
            indices[target] = swap
        }

        parts[HASH_INDEX] =
            indices.map { hash[it] }.joinToString("") + parts[HASH_INDEX].substring(HASH_LENGTH)

        return raw.substring(0, hostEnd) + parts.joinToString("/") + rest.substring(path.length)
    }

    private fun licenseToken(licenseCode: String): List<Int> {
        val license = licenseCode.replace("$", "")
        if (license.isEmpty() || license.any { !it.isDigit() }) return emptyList()

        val digits = license.map { it - '0' }
        val masked = license.replace('0', '1')
        val center = masked.length / 2
        val front = masked.take(center + 1).toLongOrNull() ?: return emptyList()
        val back = masked.substring(center).toLongOrNull() ?: return emptyList()
        val scaled = (LICENSE_FACTOR * abs(front - back)).toString().take(center + 1)

        val token = mutableListOf<Int>()
        scaled.forEachIndexed { index, char ->
            for (offset in 0 until DIGIT_WINDOW) {
                val digit = digits.getOrNull(index + offset) ?: return emptyList()
                token += (digit + (char - '0')) % DECIMAL_BASE
            }
        }
        return token
    }
}

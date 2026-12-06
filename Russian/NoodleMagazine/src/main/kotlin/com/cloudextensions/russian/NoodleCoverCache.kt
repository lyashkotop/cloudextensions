package com.cloudextensions.russian

import android.graphics.Bitmap
import java.io.File
import java.security.MessageDigest

internal object NoodleCoverCache {
    private const val MAX_CACHED_POSTERS = 192
    private val cleanup = Any()

    fun cached(video: String): String? = destination(video)?.takeIf { it.isFile && it.length() > 0 }
        ?.posterUrl()

    private fun File.posterUrl() = toURI().toASCIIString().replaceFirst("file:/", "file:///")

    private fun destination(video: String): File? {
        val cache = ImagePrefetch.cacheDirectory() ?: return null
        val key = MessageDigest.getInstance("SHA-256").digest(NoodleCatalogue.identity(video).toByteArray())
            .joinToString("") { "%02x".format(it) }
        return File(File(cache, "cloudextensions-noodle-original-covers"), "$key.jpg")
    }

    fun saveCover(video: String, jpeg: ByteArray) {
        if (jpeg.size < 3 || jpeg[0] != 0xff.toByte() || jpeg[1] != 0xd8.toByte() || jpeg[2] != 0xff.toByte()) return
        val destination = destination(video) ?: return
        val folder = destination.parentFile ?: return
        if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) return
        val temp = File.createTempFile("poster-", ".tmp", folder)
        try {
            temp.writeBytes(jpeg)
            synchronized(cleanup) {
                if (destination.isFile || !temp.renameTo(destination)) return
                val posters = folder.listFiles { file -> file.extension == "jpg" && file != destination }.orEmpty()
                posters.sortedByDescending { it.lastModified() }.drop(MAX_CACHED_POSTERS - 1).forEach { it.delete() }
            }
        } finally {
            temp.delete()
        }
    }

    internal fun Bitmap.usableAsCover(): Boolean {
        val pixels = IntArray(8 * 8)
        for (row in 0 until 8) for (column in 0 until 8) {
            val pixel = getPixel(column * width / 8, row * height / 8)
            pixels[row * 8 + column] = ((pixel shr 16 and 255) * 3 + (pixel shr 8 and 255) * 6 + (pixel and 255)) / 10
        }
        return pixels.count { it > 20 } >= 8 && pixels.max() - pixels.min() >= 16
    }
}

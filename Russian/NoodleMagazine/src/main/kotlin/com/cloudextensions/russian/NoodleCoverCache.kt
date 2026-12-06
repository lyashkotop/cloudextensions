package com.cloudextensions.russian

import android.graphics.Bitmap
import java.io.File
import java.security.MessageDigest

internal fun ByteArray.hasJpegSignature(): Boolean =
    size >= 3 && this[0] == 0xff.toByte() && this[1] == 0xd8.toByte() && this[2] == 0xff.toByte()

internal object NoodleCoverCache {
    private const val MAX_CACHED_POSTERS = 192
    private const val MAX_HOME_THUMBNAILS = 768
    private const val MAX_HOME_BYTES = 64L * 1024 * 1024
    private val cleanup = Any()

    fun cached(video: String, home: Boolean = false): String? =
        cachedFile(video, thumbnail = false) ?: if (home) cachedFile(video, thumbnail = true) else null

    private fun cachedFile(video: String, thumbnail: Boolean): String? =
        destination(video, thumbnail)?.takeIf { it.isFile && it.length() > 0 }?.posterUrl()

    private fun File.posterUrl() = toURI().toASCIIString().replaceFirst("file:/", "file:///")

    private fun destination(video: String, thumbnail: Boolean): File? {
        val cache = ImagePrefetch.cacheDirectory() ?: return null
        val key = MessageDigest.getInstance("SHA-256").digest(NoodleCatalogue.identity(video).toByteArray())
            .joinToString("") { "%02x".format(it) }
        val folder = if (thumbnail) "cloudextensions-noodle-home-thumbnails" else "cloudextensions-noodle-original-covers"
        return File(File(cache, folder), "$key.jpg")
    }

    fun saveCover(video: String, jpeg: ByteArray, thumbnail: Boolean) {
        if (!jpeg.hasJpegSignature()) return
        val destination = destination(video, thumbnail) ?: return
        val folder = destination.parentFile ?: return
        if (!folder.isDirectory && !folder.mkdirs() && !folder.isDirectory) return
        val temp = File.createTempFile("poster-", ".tmp", folder)
        try {
            temp.writeBytes(jpeg)
            synchronized(cleanup) {
                if (destination.isFile || !temp.renameTo(destination)) return
                val posters = folder.listFiles { file -> file.extension == "jpg" && file != destination }.orEmpty()
                val capacity = if (thumbnail) MAX_HOME_THUMBNAILS else MAX_CACHED_POSTERS
                var bytesLeft = MAX_HOME_BYTES - jpeg.size
                posters.sortedByDescending { it.lastModified() }.forEachIndexed { index, file ->
                    val length = if (thumbnail) file.length() else 0
                    if (index >= capacity - 1 || length > bytesLeft) file.delete() else bytesLeft -= length
                }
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

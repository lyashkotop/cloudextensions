package com.cloudextensions.russian

import android.content.Context
import okio.Path

/** Reuse thumbnails the CloudStream image loader has already downloaded. */
internal object NoodleHostCoverCache {
    private const val MAX_IMAGE_BYTES = 1_048_576L
    @Volatile private var context: Context? = null

    fun configure(value: Context) {
        context = value.applicationContext
    }

    private val access by lazy {
        fun find(prefix: String, singleton: String, getter: String) = runCatching {
            CacheAccess(prefix, Class.forName(singleton).getMethod(getter, Context::class.java))
        }.getOrNull()

        find("coil3", "coil3.SingletonImageLoader", "get")
            ?: find("coil", "coil.Coil", "imageLoader")
    }

    fun read(url: String): ByteArray? = runCatching {
        val currentContext = context ?: return@runCatching null
        access?.read(currentContext, url)
    }.getOrNull()

    private class CacheAccess(prefix: String, private val loader: java.lang.reflect.Method) {
        private val diskCache = Class.forName("$prefix.ImageLoader").getMethod("getDiskCache")
        private val openSnapshot = Class.forName("$prefix.disk.DiskCache").getMethod("openSnapshot", String::class.java)
        private val data = Class.forName("$prefix.disk.DiskCache\$Snapshot").getMethod("getData")

        fun read(context: Context, url: String): ByteArray? {
            val cache = diskCache.invoke(loader.invoke(null, context)) ?: return null
            val snapshot = openSnapshot.invoke(cache, url) as? AutoCloseable ?: return null
            return snapshot.use {
                val file = (data.invoke(it) as? Path)?.toFile() ?: return@use null
                file.takeIf { it.isFile && it.length() in 1..MAX_IMAGE_BYTES }?.readBytes()
            }
        }
    }
}

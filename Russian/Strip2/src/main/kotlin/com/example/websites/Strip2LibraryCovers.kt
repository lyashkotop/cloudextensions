package com.example.websites

import android.content.Context
import com.cloudextensions.russian.Network
import com.cloudextensions.russian.ReliableProvider
import com.cloudextensions.russian.RequestLimits
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MovieLoadResponse
import com.lagradost.cloudstream3.app
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request

private const val DOWNLOAD_MS = 1300L
private const val OVERSIZE_BYTES = 1_048_577L
private const val MIN_HEADER_BYTES = 4
private const val CACHE_MIB = 96L
private const val KIB = 1024

/** The CloudStream library persists a poster URL without its request headers. */
internal class Strip2LibraryCovers(source: Strip2Provider, context: Context) :
    ReliableProvider(source) {
    private val directory = File(context.filesDir, "strip2-library-covers")
    private val writes = Any()

    override suspend fun load(url: String): LoadResponse {
        val loaded = super.load(url)
        val response = loaded as? MovieLoadResponse ?: return loaded
        val path = url.toHttpUrlOrNull()?.pathSegments ?: return response
        if (path.firstOrNull() != "video") return response
        val video =
            path.getOrNull(1)?.takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
                ?: return response
        val file = File(directory, "$video.jpg")
        val local =
            RequestLimits.optional(DOWNLOAD_MS) {
                if (file.isFile && file.length() > 0) file
                else response.posterUrl?.let { download(response, it, file) }
            } ?: return response
        return response.copy(
            posterUrl = local.toURI().toASCIIString().replaceFirst("file:/", "file:///"),
            posterHeaders = emptyMap(),
        )
    }

    private suspend fun download(response: MovieLoadResponse, poster: String, file: File): File? {
        val request =
            Request.Builder()
                .url(poster)
                .apply {
                    response.posterHeaders.orEmpty().forEach { (name, value) ->
                        header(name, value)
                    }
                }
                .build()
        val bytes =
            Network.read(request, app.baseClient) { res ->
                val body = res.body?.source() ?: return@read null
                if (!res.isSuccessful || body.request(OVERSIZE_BYTES)) null
                else body.readByteArray()
            } ?: return null
        if (
            bytes.size < MIN_HEADER_BYTES ||
                bytes[0] != 0xff.toByte() ||
                bytes[1] != 0xd8.toByte() ||
                bytes[bytes.lastIndex - 1] != 0xff.toByte() ||
                bytes.last() != 0xd9.toByte()
        )
            return null
        return withContext(Dispatchers.IO) {
            synchronized(writes) {
                if (!directory.isDirectory && !directory.mkdirs()) return@synchronized null
                if (file.isFile && file.length() > 0) return@synchronized file
                val temporary = File.createTempFile("poster-", ".jpg", directory)
                try {
                    temporary.writeBytes(bytes)
                    if (!temporary.renameTo(file)) return@synchronized null
                } finally {
                    temporary.delete()
                }
                var remaining = CACHE_MIB * KIB * KIB - bytes.size
                directory
                    .listFiles { candidate -> candidate != file && candidate.extension == "jpg" }
                    ?.sortedByDescending { it.lastModified() }
                    ?.forEach { candidate ->
                        if (candidate.length() > remaining) candidate.delete()
                        else remaining -= candidate.length()
                    }
                file
            }
        }
    }
}

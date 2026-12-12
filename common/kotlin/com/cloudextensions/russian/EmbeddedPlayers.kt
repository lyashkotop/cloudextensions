package com.cloudextensions.russian

import java.net.URI
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.nodes.Document

private const val PADDING_INDEX = 64
private const val SYMBOL_BITS = 6
private const val BYTE_BITS = 8
private const val BYTE_MASK = 255
private const val HEX_BASE = 16
private const val PLAYER_TIMEOUT_MS = 5000L

/** Player data belongs to the requested source, never to advertisements or another feed item. */
object EmbeddedPlayers {
    internal fun isXHamsterHost(host: String) = host in setOf("xhamster.com", "ru.xhamster.com")

    fun initials(page: Document): JSONObject? {
        for (script in page.select("script")) {
            val match = Regex("window\\.initials\\s*=\\s*").find(script.data()) ?: continue
            return try {
                JSONTokener(script.data().substring(match.range.last + 1)).nextValue()
                    as? JSONObject
            } catch (_: Exception) {
                null
            }
        }
        return null
    }

    fun original(page: Document): String? {
        val host =
            try {
                URI(page.baseUri()).host.orEmpty().removePrefix("www.")
            } catch (_: Exception) {
                return null
            }
        if (!isXHamsterHost(host)) return null
        val url =
            initials(page)?.optJSONObject("sharingComponent")?.optString("shareLink") ?: return null
        return absolute(page.baseUri(), url)?.takeIf {
            isXHamsterHost(URI(it).host.orEmpty().removePrefix("www.")) && it != page.baseUri()
        }
    }

    fun sources(page: Document): List<Playback.Source> {
        if (
            try {
                !isXHamsterHost(URI(page.baseUri()).host.orEmpty().removePrefix("www."))
            } catch (_: Exception) {
                true
            }
        )
            return emptyList()
        val data =
            initials(page)?.optJSONObject("xplayerSettings")?.optJSONObject("sources")
                ?: return emptyList()
        val result = mutableListOf<Playback.Source>()
        // Apply the same public URL transformation as the site's player.
        fun add(item: JSONObject) {
            val url = PlayerUrls.decode(item.optString("url"))
            if (url.startsWith("https://") || url.startsWith("http://"))
                result += Playback.Source(url, item.optString("quality"))
        }
        data.optJSONObject("hls")?.optJSONObject("h264")?.let(::add)
        val standard = data.optJSONObject("standard")?.optJSONArray("h264")
        if (standard != null)
            for (i in 0 until standard.length()) standard.optJSONObject(i)?.let(::add)
        return result
    }

    private val videoApiHosts =
        setOf(
            "abxxx.com",
            "bdsmx-porn.com",
            "bdsmx.tube",
            "abbdsm.com",
            "ablesbian.com",
            "fapornot.com",
            "inporn.com",
            "lesbigo.com",
            "pornl.com",
            "xmilf.com",
            "01tube.com",
            "aniporn.com",
            "boobse.com",
            "manysex.com",
            "porntop.com",
            "ztxxx.com",
        )
    private val videoApiPath = Regex("^/videos?/(\\d+)(?:/|$)")

    internal fun abOrigin(page: Document): String? {
        val uri =
            try {
                URI(page.baseUri())
            } catch (_: Exception) {
                return null
            }
        val host = uri.host.orEmpty().removePrefix("www.")
        return "https://$host".takeIf { host in videoApiHosts }
    }

    internal fun abId(page: Document): String? {
        if (abOrigin(page) == null) return null
        return videoApiPath.find(URI(page.baseUri()).path.orEmpty())?.groupValues?.get(1)
    }

    fun decodeAb(value: String): String? =
        try {
            val alphabet = "АВСDЕFGHIJKLМNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789.,~"
            // The player's public base164 alphabet substitutes Cyrillic characters and punctuation.
            val bytes = java.io.ByteArrayOutputStream()
            var buffer = 0
            var bits = 0
            for (character in value) {
                val index = alphabet.indexOf(character)
                if (index == PADDING_INDEX) break
                if (index < 0) continue
                buffer = (buffer shl SYMBOL_BITS) or index
                bits += SYMBOL_BITS
                if (bits >= BYTE_BITS) {
                    bits -= BYTE_BITS
                    bytes.write((buffer shr bits) and BYTE_MASK)
                }
            }
            val decoded = String(bytes.toByteArray(), Charsets.ISO_8859_1)
            Regex("%([0-9a-fA-F]{2})")
                .replace(decoded) { it.groupValues[1].toInt(HEX_BASE).toChar().toString() }
                .takeIf { it.startsWith("/get_file/") || it.startsWith("https://") }
        } catch (_: Exception) {
            null
        }

    suspend fun abSources(page: Document): List<Playback.Source> {
        val id = abId(page) ?: return emptyList()
        val origin = abOrigin(page) ?: return emptyList()
        return abFiles(origin, id, page.baseUri())
    }

    internal suspend fun abFiles(
        origin: String,
        id: String,
        referer: String,
    ): List<Playback.Source> {
        val endpoint = "$origin/api/videofile.php?video_id=$id&lifetime=8640000"
        val raw =
            RequestLimits.optional(PLAYER_TIMEOUT_MS) {
                Network.page(PageRequest(endpoint), referer).wholeText()
            } ?: return emptyList()
        val files =
            try {
                JSONArray(raw)
            } catch (_: Exception) {
                return emptyList()
            }
        return (0 until files.length()).mapNotNull { i ->
            val file = files.optJSONObject(i) ?: return@mapNotNull null
            if (file.optString("format") == "_tr.mp4") return@mapNotNull null
            val url =
                absolute(referer, decodeAb(file.optString("video_url"))) ?: return@mapNotNull null
            // Format names do not establish an exact numeric resolution.
            Playback.Source(url)
        }
    }
}

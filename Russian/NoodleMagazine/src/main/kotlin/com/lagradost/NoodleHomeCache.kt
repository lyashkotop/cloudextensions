package com.lagradost

import com.cloudextensions.russian.VideoCard
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private const val MAX_AGE_MS = 21_600_000L // six hours
private const val MAX_BYTES = 128_000L
private const val TAGS_INDEX = 3
private const val HEX_RADIX = 16

/** A small snapshot of each first page for a quick reopen of the app. */
internal class NoodleHomeCache(private val directory: File) {
    data class Page(val number: Int, val cards: List<VideoCard>)

    suspend fun read(section: String): Page? =
        withContext(Dispatchers.IO) {
            runCatching {
                    val file = file(section)
                    val age = System.currentTimeMillis() - file.lastModified()
                    if (age !in 0 until MAX_AGE_MS || file.length() !in 1..MAX_BYTES)
                        return@runCatching null

                    val snapshot = JSONObject(file.readText())
                    val page = snapshot.getInt("page")
                    if (snapshot.optString("section") != section || page !in 1..HOME_PAGES)
                        return@runCatching null

                    val cards = snapshot.getJSONArray("cards")
                    val items =
                        (0 until cards.length()).map { index ->
                            val card = cards.getJSONArray(index)
                            val tags = card.getJSONArray(TAGS_INDEX)
                            VideoCard(
                                card.getString(0),
                                card.getString(1),
                                card.optString(2).ifBlank { null },
                                tags = (0 until tags.length()).map(tags::getString),
                            )
                        }
                    Page(page, items).takeIf { items.isNotEmpty() }
                }
                .getOrNull()
        }

    suspend fun write(section: String, page: Int, cards: List<VideoCard>) =
        withContext(Dispatchers.IO) {
            if (cards.isEmpty() || page !in 1..HOME_PAGES) return@withContext
            runCatching {
                val items = JSONArray()
                cards.forEach { card ->
                    items.put(
                        JSONArray()
                            .put(card.title)
                            .put(card.url)
                            .put(card.poster.orEmpty())
                            .put(JSONArray(card.tags))
                    )
                }
                val snapshot =
                    JSONObject().put("section", section).put("page", page).put("cards", items)
                directory.mkdirs()
                val temp = File.createTempFile("page", ".tmp", directory)
                try {
                    temp.writeText(snapshot.toString())
                    temp.renameTo(file(section))
                } finally {
                    temp.delete()
                }
            }
            Unit
        }

    private fun file(section: String) =
        File(directory, section.hashCode().toUInt().toString(HEX_RADIX) + ".json")
}

package com.cloudextensions.russian

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

// --live-dir needs the compiled Russian providers on the JVM classpath.
internal fun providerSpec(className: String): SiteSpec =
    Class.forName(className)
        .asSubclass(RussianProvider::class.java)
        .getDeclaredConstructor()
        .newInstance()
        .spec

private val specs = mutableMapOf<String, SiteSpec>()

private fun readSiteSpec(id: String): SiteSpec =
    specs.getOrPut(id) {
        val manifest = JSONObject(File("Russian/$id/plugin.json").readText())
        providerSpec(manifest.getString("providerClass")).also {
            check(it.id == id) { "Expected $id, got ${it.id}" }
        }
    }

internal fun live(directory: File) {
    val access = JSONArray(File(directory, "access.json").readText())
    val details = JSONArray(File(directory, "details-access.json").readText())
    val report = JSONArray()
    for (i in 0 until access.length()) {
        val record = access.getJSONObject(i)
        val id = record.getString("site")
        val spec = readSiteSpec(id)
        val page =
            Jsoup.parse(File(directory, "pages/$id.html").readText(), record.getString("url"))
        val cards = Metadata.cards(page, spec)
        val info =
            (0 until details.length())
                .map { details.getJSONObject(it) }
                .first { it.getString("site") == id }
        val doc =
            Jsoup.parse(File(directory, "pages/$id-detail.html").readText(), info.getString("url"))
        val detail = Metadata.detail(doc, spec)
        verify(cards.isNotEmpty(), "live $id catalogue")
        verify(detail.title.isNotBlank(), "live $id title")
        verify(detail.duration.isNotBlank(), "live $id exact duration")
        verify(detail.tags.isNotEmpty(), "live $id tags")
        verify(detail.tags.none { it in listOf("ра", "для") }, "live $id no fragment tags")
        val item =
            JSONObject()
                .put("site", id)
                .put("cards", cards.size)
                .put("titleLength", detail.title.length)
                .put("descriptionLength", detail.description.length)
                .put("tags", detail.tags.size)
                .put("duration", detail.duration)
                .put("poster", detail.poster != null)
        report.put(item)
    }
    File(directory, "kotlin-metadata-results.json").writeText(report.toString(2))
    println(report.toString())
}

internal fun searchLive(directory: File) {
    val records = JSONArray(File(directory, "search-access.json").readText())
    val report = JSONArray()
    val counts = mutableMapOf<String, Int>()
    val firstPages = mutableMapOf<String, Set<String>>()
    for (i in 0 until records.length()) {
        val record = records.getJSONObject(i)
        val id = record.getString("site")
        val spec = readSiteSpec(id)
        val page =
            Jsoup.parse(
                File(directory, "search/" + record.getString("file")).readText(),
                record.getString("url"),
            )
        page.attr("data-response-code", record.getInt("http").toString())
        val data =
            record.optJSONObject("data")?.let { item ->
                item.keys().asSequence().associateWith { item.getString(it) }
            }
        val request = PageRequest(record.getString("request"), data, true)
        val cards = Metadata.searchCards(page, spec, request)
        if (record.getString("kind") == "translated") firstPages[id] = cards.map { it.url }.toSet()
        if (record.getString("kind") == "translated-page2")
            verify(
                cards.isNotEmpty() && cards.any { it.url !in firstPages[id].orEmpty() },
                "$id second page has real additional results",
            )
        if (record.getString("kind") == "empty")
            verify(cards.isEmpty(), "$id empty query must not return trending")
        else counts[id] = (counts[id] ?: 0) + cards.size
        val next = Pagination.next(page, request)
        report.put(
            JSONObject()
                .put("site", id)
                .put("kind", record.getString("kind"))
                .put("cards", cards.size)
                .put("next", next != null)
                .put("nextUrl", next?.url.orEmpty())
                .put("http", record.getInt("http"))
        )
    }
    for ((id, count) in counts) verify(
        count > 0,
        "$id original + translated query has actual results",
    )
    File(directory, "kotlin-search-results.json").writeText(report.toString(2))
    println(report.toString())
}

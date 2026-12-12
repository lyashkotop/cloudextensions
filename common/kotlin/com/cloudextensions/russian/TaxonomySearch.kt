package com.cloudextensions.russian

import java.net.URI
import java.util.Locale
import org.jsoup.nodes.Document

private const val MAX_LABEL_WORDS = 3

internal object TaxonomySearch {
    private val word = Regex("""[\p{L}\p{N}]+(?:[-'][\p{L}\p{N}]+)*""")
    private val count =
        Regex(
            """\s+(?:\(\d[\d ,.]*\)|\d[\d ,.]*[kKmM]?)(?:\s+(?:videos?|видео))?$""",
            RegexOption.IGNORE_CASE,
        )
    private val leadingCount = Regex("""^\d[\d,.]*[kKmM]?\s+""")
    private val taxonomyPath =
        Regex(
            """/(t|tags?|categor(?:y|ies)|c|cat|free_porn|genres?)/([^/]+)""",
            RegexOption.IGNORE_CASE,
        )

    private fun normalized(value: String): String =
        Metadata.clean(value.replace('_', ' ').replace('-', ' ')).lowercase(Locale.ROOT)

    fun terms(query: String): Set<String> {
        val label = normalized(query)
        val words = label.split(' ')
        return if (words.size in 1..MAX_LABEL_WORDS && words.all(word::matches)) setOf(label)
        else emptySet()
    }

    fun matches(label: String, terms: Set<String>, expandGenre: Boolean = false): Boolean {
        val cleaned = normalized(leadingCount.replace(count.replace(Metadata.clean(label), ""), ""))
        if (cleaned in terms) return true
        if (!expandGenre) return false
        return cleaned.split(',', '/', '·').any { part ->
            Translation.searchAliases(part).flatMap(::terms).any(terms::contains)
        }
    }

    fun matchesPath(path: String, terms: Set<String>, expandGenre: Boolean = false): Boolean {
        val location = runCatching { URI(path).path }.getOrNull() ?: path
        val slug =
            taxonomyPath.find(location)?.groupValues?.get(2)
                ?: location.trim('/').takeIf { '/' !in it }
                ?: return false
        return matches(slug, terms, expandGenre)
    }

    fun kind(url: String): String? {
        val path = runCatching { URI(url).path }.getOrNull().orEmpty()
        val segment = taxonomyPath.find(path)?.groupValues?.get(1)?.lowercase() ?: return null
        return if (segment == "t" || segment.startsWith("tag")) "tag" else "category"
    }

    fun links(page: Document, terms: Set<String>, expandGenre: Boolean = false): List<Section> {
        val base = URI(page.baseUri())
        val host = base.host.orEmpty().removePrefix("www.")
        return page.select("a[href]").mapNotNull { link ->
            val name = link.text().ifBlank { link.attr("title") }
            val url = absolute(page.baseUri(), link.attr("href")) ?: return@mapNotNull null
            val uri = URI(url)
            if (uri.host.orEmpty().removePrefix("www.") != host) return@mapNotNull null
            val path = uri.path.orEmpty()
            val pathMatches = matchesPath(path, terms, expandGenre)
            if (kind(path) == null && !(expandGenre && pathMatches)) return@mapNotNull null
            if (
                !pathMatches &&
                    !matches(name, terms, expandGenre) &&
                    !matches(link.attr("title"), terms, expandGenre)
            )
                return@mapNotNull null
            Section(name, url)
        }
    }

    fun directories(page: Document, includeCategories: Boolean): List<String> {
        val host = URI(page.baseUri()).host.orEmpty().removePrefix("www.")
        val names = if (includeCategories) setOf("tags", "categories") else setOf("tags")
        return page
            .select("a[href]")
            .mapNotNull { link ->
                val url = absolute(page.baseUri(), link.attr("href")) ?: return@mapNotNull null
                val uri = URI(url)
                url.takeIf {
                    uri.host.orEmpty().removePrefix("www.") == host &&
                        uri.path.orEmpty().trim('/').lowercase() in names
                }
            }
            .distinctBy { URI(it).path.trim('/').lowercase() }
    }
}

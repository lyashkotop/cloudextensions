package com.cloudextensions.russian

import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.newSearchResponseList
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

private const val EXTENDED_REVIEW_MS = 10_000L
private const val DEFAULT_REVIEW_MS = 6_500L
private const val REVIEW_START_NS = 10_000_000_000L

internal class SearchQueries(
    private val query: String,
    private val page: Int,
    private val history: SearchHistory,
    private val providerId: String?,
    private val requiresSearchReview: Boolean,
    private val request: suspend (String) -> SearchResponseList?,
) {
    private data class Batch(
        val term: String,
        val response: SearchResponseList?,
        val error: Exception? = null,
    )

    private val translatedBudget =
        if (providerId == "TubeSafari" || providerId == "RoughXXXTube") EXTENDED_REVIEW_MS
        else DEFAULT_REVIEW_MS

    private suspend fun branch(term: String): Batch =
        try {
            Batch(term, request(term))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Batch(term, null, e)
        }

    private fun active(term: String) = page <= (history.aliasEnds[term] ?: Int.MAX_VALUE)

    private suspend fun alternative(term: String) =
        RequestLimits.optional(translatedBudget) { branch(term) }

    private suspend fun bilingual(companion: Deferred<String?>): List<Batch> = coroutineScope {
        val reviewStart = System.nanoTime() + REVIEW_START_NS
        val original = async { branch(query) }
        val translated = async { companion.await()?.takeIf(::active)?.let { alternative(it) } }
        val originalFirst = select {
            original.onAwait { true }
            translated.onAwait { false }
        }
        val first = if (originalFirst) original.await() else translated.await()
        val other = if (originalFirst) translated else original
        val second =
            if (
                requiresSearchReview &&
                    !first?.response?.items.isNullOrEmpty() &&
                    !other.isCompleted
            ) {
                // Reserve time to validate the first results.
                withTimeoutOrNull(remainingMillis(reviewStart)) { other.await() }
                    .also { other.cancel() }
            } else other.await()
        val alias = if (originalFirst) second else first
        if (alias?.response?.hasNext == false) history.aliasEnds[alias.term] = page
        if (originalFirst) listOfNotNull(first, second) else listOfNotNull(second, first)
    }

    private suspend fun variants(forms: List<String>): List<Batch> = coroutineScope {
        val clean = Metadata.clean(query)
        val terms = listOf(query) + forms.filterNot { it.equals(clean, ignoreCase = true) }
        val batches =
            terms
                .filter(::active)
                .map { term -> async { if (term == query) branch(term) else alternative(term) } }
                .awaitAll()
                .filterNotNull()
        for (batch in batches) if (batch.response?.hasNext == false)
            history.aliasEnds[batch.term] = page
        batches
    }

    private fun translatedTerm(batches: List<Batch>, forms: List<String>): String? =
        if (providerId == "ProstoPorno" && forms.isEmpty() && Translation.target(query) == "ru") {
            batches.firstOrNull { it.term != query && !it.response?.items.isNullOrEmpty() }?.term
        } else null

    suspend fun responses(
        forms: List<String>,
        companion: Deferred<String?>,
    ): List<SearchResponseList> {
        val batches = if (forms.isEmpty()) bilingual(companion) else variants(forms)
        val translatedTerm = translatedTerm(batches, forms)
        val orderedBatches =
            if (providerId == "NoodleMagazine")
                batches.sortedBy { !russianLetters.containsMatchIn(it.term) }
            else batches
        val responses =
            orderedBatches.mapNotNull { batch ->
                val response = batch.response ?: return@mapNotNull null
                if (translatedTerm == null || batch.term != query || response.items.size !in 1..2)
                    return@mapNotNull response
                // A short English listing can contain unrelated suggestions.
                val matching =
                    response.items.filter { card ->
                        val text =
                            (listOf(card.name) + Metadata.cardTags(card.url)).joinToString(" ")
                        SearchListingEvidence.matchesTitle(text, query) ||
                            SearchListingEvidence.matchesTitle(text, translatedTerm)
                    }
                newSearchResponseList(matching, response.hasNext)
            }
        if (
            responses.isEmpty() ||
                providerId == "BdsmPorn" && responses.none { it.items.isNotEmpty() }
        ) {
            batches.firstNotNullOfOrNull { it.error }?.let { throw it }
        }

        return responses
    }
}

package com.cloudextensions.russian

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** Opt-in measurements for the JVM probe. Parallel phase times can overlap. */
class SearchMeasurements : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<SearchMeasurements>

    private val phases = linkedMapOf<String, Pair<Int, Long>>()
    private val original = hashSetOf<String>()
    private val companion = hashSetOf<String>()
    private var added = 0

    internal fun matches(keys: List<String>, originalQuery: Boolean) {
        synchronized(this) { (if (originalQuery) original else companion).addAll(keys) }
    }

    internal fun displayed(keys: List<String>) {
        synchronized(this) { added = keys.count { it in companion && it !in original } }
    }

    fun fields(): Map<String, Any> = synchronized(this) {
        mapOf(
            "phases" to phases.mapValues { (_, total) ->
                mapOf("calls" to total.first, "elapsed_ms" to total.second / 1_000_000)
            },
            "unique_companion_cards" to added,
        )
    }

    internal fun record(phase: String, started: Long) {
        synchronized(this) {
            val (calls, elapsed) = phases[phase] ?: (0 to 0L)
            phases[phase] = (calls + 1) to (elapsed + System.nanoTime() - started)
        }
    }
}

internal suspend inline fun <T> measureSearch(phase: String, block: () -> T): T {
    val profile = coroutineContext[SearchMeasurements] ?: return block()
    val started = System.nanoTime()
    try {
        return block()
    } finally {
        profile.record(phase, started)
    }
}

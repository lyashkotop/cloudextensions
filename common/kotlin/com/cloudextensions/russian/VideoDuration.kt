package com.cloudextensions.russian

import com.lagradost.cloudstream3.LoadResponse

private const val CLOCK_BASE = 60
private const val SECONDS_PER_MINUTE = 60

private fun seconds(clock: String): Long? {
    if (clock.isBlank()) return null
    return clock
        .split(':')
        .fold(0L) { total, component ->
            total * CLOCK_BASE + (component.substringBefore('.').toLongOrNull() ?: return null)
        }
        .takeIf { it > 0 }
}

fun LoadResponse.applyVideoDuration(raw: String?) {
    val clock = Metadata.timing(raw.orEmpty())
    val seconds = seconds(clock) ?: return
    duration =
        (seconds / SECONDS_PER_MINUTE).coerceAtLeast(1).takeIf { it <= Int.MAX_VALUE }?.toInt()
}

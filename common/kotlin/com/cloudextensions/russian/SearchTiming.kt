package com.cloudextensions.russian

private const val SPARSE_RESERVE_NS = 4_500_000_000L
private const val RECHECK_RESERVE_NS = 750_000_000L
private const val RECHECK_NS = 2_000_000_000L
private const val EXTRA_NS = 250_000_000L
private const val LISTING_RESERVE_NS = 2_000_000_000L
private const val FIRST_PAGE_MARGIN_NS = 400_000_000L
private const val SPARSE_SEARCH_RECHECK_MS = 5_500L
private const val FIRST_PAGE_EXTRA_MS = 1_200L
private const val SEARCH_REVIEW_BUDGET_MS = 1_600L
private const val REQUIRED_SEARCH_REVIEW_BUDGET_MS = 6_000L
private const val FIRST_PAGE_TARGET_MS = 3_000L

internal fun remainingMillis(deadline: Long) = (deadline - System.nanoTime()) / NS_PER_MS

internal class SearchTiming(
    listingMs: Long,
    val firstPage: Boolean,
    val sparse: SparseFirstPage?,
    val quickStart: Boolean,
) {
    private val started = System.nanoTime()
    val listing = started + listingMs * NS_PER_MS
    val reviewLimit = listing - LISTING_RESERVE_NS
    private val firstTarget = started + FIRST_PAGE_TARGET_MS * NS_PER_MS
    val related = listing + (sparse?.relatedReserveMs ?: 0L) * NS_PER_MS
    val minimum = sparse?.minimum ?: SEARCH_PAGE_MINIMUM
    var fast = quickStart
    var review: Long? = null
    private var retry: Long? = null
    private var extra: Long? = null
    val expanding
        get() = extra != null

    val retryExpired
        get() = retry?.let { remainingMillis(it) <= 0 } == true

    fun fetchDeadline(size: Int): Long? {
        val initial = review
        if (expanding || !firstPage || size >= minimum) return extra ?: initial
        val policy = sparse?.takeIf { size > 0 }
        return when {
            policy != null ->
                retry
                    ?: minOf(
                        listing - SPARSE_RESERVE_NS,
                        System.nanoTime() + policy.retryBudgetMs * NS_PER_MS,
                    )
            initial != null ->
                retry
                    ?: minOf(
                        listing - RECHECK_RESERVE_NS,
                        maxOf(System.nanoTime(), initial) + SPARSE_SEARCH_RECHECK_MS * NS_PER_MS,
                    )
            else -> null
        }?.also { retry = it }
    }

    fun reviewDeadline(fetchDeadline: Long?, strict: Boolean): Long {
        if (fetchDeadline != null) return fetchDeadline
        val budget = if (strict) REQUIRED_SEARCH_REVIEW_BUDGET_MS else SEARCH_REVIEW_BUDGET_MS
        return minOf(reviewLimit, System.nanoTime() + budget * NS_PER_MS).also { review = it }
    }

    fun initialDeadline(deadline: Long, tube: Boolean, size: Int): Long =
        when {
            !fast -> deadline
            tube && size > 0 -> minOf(deadline, System.nanoTime() + RECHECK_NS)
            size >= SEARCH_PAGE_MINIMUM ->
                minOf(
                    deadline,
                    maxOf(System.nanoTime() + EXTRA_NS, firstTarget - FIRST_PAGE_MARGIN_NS),
                )
            else -> deadline
        }

    fun canExpand(size: Int) = firstPage && size > 0 && (sparse == null || size > 2)

    fun expand(size: Int): Long {
        fast = false
        // Leave slow overflow for the saved cursor once a full display page is ready.
        val budget = if (size >= SEARCH_PAGE_SIZE) EXTRA_NS else FIRST_PAGE_EXTRA_MS * NS_PER_MS
        return minOf(reviewLimit, System.nanoTime() + budget).also { extra = it }
    }

    fun coverDeadline(): Long =
        if (fast) minOf(listing, maxOf(System.nanoTime() + FIRST_PAGE_MARGIN_NS, firstTarget))
        else listing
}

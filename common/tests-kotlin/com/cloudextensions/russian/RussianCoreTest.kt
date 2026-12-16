package com.cloudextensions.russian

import java.io.File

private const val SMALL_ID = 999L
private const val GROUPED_ID = 1_234_567L

private var checks = 0

internal fun verify(value: Boolean, message: String) {
    checks++
    check(value) { message }
}

fun main(args: Array<String>) {
    verify(KvsUrls.videoBucket(SMALL_ID) == "0/0", "KVS initial directory")
    verify(KvsUrls.videoBucket(GROUPED_ID) == "1000000/1234000", "KVS directory grouping")
    verify(
        providerSpec(FixtureProvider::class.java.name) == spec,
        "saved page checks use the provider's actual configuration",
    )
    testSearchPaging()
    testSparseProviderFillsFromNextSourcePage()
    testStrictSearchSkipsUnverifiedCards()
    testConcurrentSearchReviews()
    testHomeCategoriesAndFirstPage()
    testSearchPageWindow()
    testSmallSearchCache()
    testCategoryWithoutSearchResults()
    testRecommendations()
    ListingChecks.run()
    PlaybackChecks.run()
    AggregatorChecks.run()
    MetadataChecks.run()
    PageChecks.run()
    PolicyChecks.run()
    if (args.size == 2 && args[0] == "--live-dir") {
        live(File(args[1]))
        searchLive(File(args[1]))
    }
    println("PASS $checks Kotlin core checks; no Android or live-playback claims")
    // The standalone test process can exit once all checks finish, even while HTTP workers are
    // idle.
    kotlin.system.exitProcess(0)
}

private class FixtureProvider : RussianProvider(spec)

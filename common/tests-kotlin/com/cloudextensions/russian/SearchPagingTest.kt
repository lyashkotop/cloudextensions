package com.cloudextensions.russian

import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

private const val NOISE_ID = 90
private const val SLOW_TAIL_MS = 600L
private const val PRIMARY_MS = 1_000L
private const val TRANSLATION_MS = 3_300L
private const val TRANSLATED_START = 4
private const val FILTER_START = 3
private const val SECOND_POSTER_START = 13
private const val LAST_POSTER = 24
private const val POSTER_DELAY_MS = 25L
private const val POSTER_COUNT = 12
private const val FIRST_END = 47
private const val VISIBLE_COVERS = 3
private const val SECOND_START = 48
private const val LAST_ID = 53
private const val MATCH_COUNT = 6
private const val FIRST_NEW_ID = 6
private const val ORIGINAL_COUNT = 5
private const val REFRESH_WAIT_MS = 700L
private const val TRANSLATED_END = 9
private const val FAST_PREFIX = 7
private const val STRICT_TOTAL = 24
private const val SLOW_QUERY_MS = 2_000L
private const val SLOW_PAGE_MS = 1_300L
private const val FOLLOW_UP_MS = 1_800L
private const val SPARSE_END = 6
private const val LATE_PAGE = 9
private const val LATE_START = 181
private const val LATE_END = 200
private const val THIRD_START = 41
private const val THIRD_END = 60
private const val PAGE_SIZE = 20
private const val SECOND_PAGE_START = 21
private const val TWO_PAGES = 40
private const val SPARSE_COUNT = 5
private const val WINDOW_SIZE = 10
private const val PREFETCHED_COUNT = 12
private const val SOURCE_PAGES = 11
private const val EXTRA_ID = 9
private const val FIRST_BATCH_END = 3
private const val SECOND_BATCH_START = 4
private const val SECOND_BATCH_END = 8
private const val FINAL_ID = 12
private const val REVIEW_TOTAL = 12
private const val BLOCKED_ID = 10
private const val MISSING_ID = 11
private const val STRIP_VISIBLE = 9
private const val HOME_CARD_COUNT = 3
private const val MIN_CATEGORIES = 10

private class SearchCatalogue(
    private val poster: String,
    private val noisyEnglish: Boolean = false,
) : MainAPI() {
    override var lang = "ru"
    override var mainUrl = "https://catalogue.example"
    val requests = mutableListOf<Pair<String, Int>>()

    override suspend fun search(query: String, page: Int): SearchResponseList {
        requests += query to page
        val ids =
            when {
                query == "amateur" && page == 1 -> 1..FIRST_END
                query == "amateur" && page == 2 -> FIRST_END..LAST_ID
                query == "girlfriend" && noisyEnglish -> NOISE_ID..NOISE_ID
                query == "подруга" || query == "girlfriend" -> 1..MATCH_COUNT
                else -> IntRange.EMPTY
            }
        val cards =
            ids.map { id ->
                newMovieSearchResponse("Video $id", "$mainUrl/$id", TvType.NSFW) {
                    posterUrl = poster
                }
            }
        return newSearchResponseList(cards, query == "amateur" && page == 1)
    }

    override suspend fun load(url: String) =
        newMovieLoadResponse("Video ${url.substringAfterLast('/')}", url, TvType.NSFW, url)
}

private class StrictCatalogue(private val poster: String, private val slowTail: Boolean = false) :
    MainAPI(), SearchPolicy {
    override var lang = "ru"
    override var mainUrl = "https://strict.example"
    override val requiresListingReview = true
    private var attempts = 0

    override suspend fun search(query: String, page: Int): SearchResponseList =
        newSearchResponseList(
            (1..STRICT_TOTAL).map { id ->
                newMovieSearchResponse("Video $id", "$mainUrl/$id", TvType.NSFW) {
                    posterUrl = poster
                }
            },
            false,
        )

    override suspend fun load(url: String): LoadResponse {
        val id = url.substringAfterLast('/')
        if (slowTail && id.toInt() > FAST_PREFIX) delay(SLOW_TAIL_MS)
        if (!slowTail && id == "8" && attempts++ == 0)
            throw IOException("Temporary unavailable details")
        return newMovieLoadResponse("Video $id", url, TvType.NSFW, url)
    }
}

private class OverlappingCatalogue(private val poster: String) : MainAPI(), SearchPolicy {
    override var lang = "ru"
    override var mainUrl = "https://overlap.example"
    override val requiresListingReview = true
    private val primaryReviewed = CompletableDeferred<Unit>()

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val id =
            if (query == "подруга") "primary"
            else {
                if (withTimeoutOrNull(PRIMARY_MS) { primaryReviewed.await() } == null) {
                    return newSearchResponseList(emptyList(), false)
                }
                "translated"
            }
        return newSearchResponseList(
            listOf(
                newMovieSearchResponse("Video $id", "$mainUrl/$id", TvType.NSFW) {
                    posterUrl = poster
                }
            ),
            false,
        )
    }

    override suspend fun load(url: String): LoadResponse {
        if (url.endsWith("/primary")) primaryReviewed.complete(Unit)
        return newMovieLoadResponse("Verified video", url, TvType.NSFW, url)
    }
}

private class SlowTranslationCatalogue(
    private val poster: String,
    override val requiresListingReview: Boolean = false,
) : MainAPI(), SearchPolicy {
    override var lang = "ru"
    override var mainUrl = "https://slow-companion.example"
    val translatedCalls = java.util.concurrent.atomic.AtomicInteger()

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val ids =
            when {
                page != 1 -> IntRange.EMPTY
                query == "подруга" -> 1..ORIGINAL_COUNT
                query == "girlfriend" -> {
                    translatedCalls.incrementAndGet()
                    delay(TRANSLATION_MS)
                    TRANSLATED_START..TRANSLATED_END
                }
                else -> IntRange.EMPTY
            }
        return newSearchResponseList(
            ids.map { id ->
                newMovieSearchResponse("Video $id", "$mainUrl/$id", TvType.NSFW) {
                    posterUrl = poster
                }
            },
            false,
        )
    }

    override suspend fun load(url: String): LoadResponse =
        newMovieLoadResponse("Verified video", url, TvType.NSFW, url) {
            if (
                requiresListingReview &&
                    url.substringAfterLast('/').toInt() in FILTER_START..ORIGINAL_COUNT
            )
                tags = listOf("scat")
        }
}

private fun testNoodleSearchPosters(poster: File) = runBlocking {
    val image = poster.toURI().toString()
    val source =
        object : MainAPI(), NoodlePosterSource {
            override var lang = "ru"
            override var mainUrl = "https://noodle.example"

            override suspend fun search(query: String, page: Int): SearchResponseList {
                val ids =
                    when (page) {
                        1 -> 1..POSTER_COUNT
                        2 -> SECOND_POSTER_START..LAST_POSTER
                        else -> IntRange.EMPTY
                    }
                return newSearchResponseList(
                    ids.map {
                        newMovieSearchResponse("Video $it", "$mainUrl/video/-42_$it/", TvType.NSFW)
                    },
                    page == 1,
                )
            }

            override suspend fun load(url: String): LoadResponse =
                newMovieLoadResponse(
                    "Video ${url.substringAfterLast('_').trimEnd('/')}",
                    url,
                    TvType.NSFW,
                    url,
                )

            override suspend fun posterPage(url: String): org.jsoup.nodes.Document = error("Unused")

            override suspend fun resolvePoster(
                url: String,
                poster: String?,
                headers: Map<String, String>,
            ): String {
                delay(POSTER_DELAY_MS)
                return image
            }
        }
    val provider = ReliableProvider(source, "NoodleMagazine")
    val first = provider.search("4201", 1)
    check(first.items.size == POSTER_COUNT && first.hasNext)
    check(first.items.all { it.posterUrl == image })
    val second = provider.search("4201", 2)
    check(second.items.size == POSTER_COUNT && !second.hasNext)
    check(second.items.all { it.posterUrl == image })
    check(provider.search("4201", 2).items.all { it.posterUrl == image })
}

private fun testContextTranslation() = runBlocking {
    check(
        Translation.searchTranslation("Попалась") { text, lang ->
            check(text == "она попалась" && lang == "en")
            "She got caught."
        } == "caught"
    )
    check(
        Translation.searchTranslation("остались") { text, _ ->
            if (text == "они остались") null else "stayed"
        } == "stayed"
    )
    check(
        Translation.searchTranslation("она ушла") { text, _ ->
            check(text == "она ушла")
            "She left"
        } == "She left"
    )
    check(Translation.searchTranslation("попалась") { _, _ -> "Now you are hooked!" } == null)
}

internal fun testSearchPaging() {
    testContextTranslation()
    testLiteralCatalogueFallback()
    val poster = File.createTempFile("search-poster", ".png")
    try {
        poster.writeBytes(
            java.util.Base64.getDecoder()
                .decode(
                    "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aVp0AAAAASUVORK5CYII="
                )
        )
        testNoodleSearchPosters(poster)
        val source = SearchCatalogue(poster.toURI().toString())
        val plugin = ReliableProvider(source)
        runBlocking {
            fun SearchResponseList.ids() = items.map { it.url.substringAfterLast('/').toInt() }

            val first = plugin.search("amateur", 1)
            check(first.ids() == (1..FIRST_END).toList() && first.hasNext)
            check(
                first.items.take(VISIBLE_COVERS).all { it.posterUrl == poster.toURI().toString() }
            )
            check("домашнее" to 1 in source.requests)

            check(source.requests.all { it.second == 1 })
            val second = plugin.search("amateur", 2)
            check(second.ids() == (SECOND_START..LAST_ID).toList() && !second.hasNext)
            check(
                source.requests.filter { it.first == "amateur" }.map { it.second } == listOf(1, 2)
            )
            check(plugin.search("amateur", 2).ids() == second.ids())

            val previous = source.requests.size
            check(plugin.search("подруга", 1).items.size == MATCH_COUNT)
            check(
                source.requests.drop(previous).toSet() == setOf("подруга" to 1, "girlfriend" to 1)
            )
            val english = source.requests.size
            check(plugin.search("girlfriend", 1).ids() == (1..MATCH_COUNT).toList())
            check(source.requests.drop(english).toSet() == setOf("girlfriend" to 1, "подруга" to 1))
            val noisy = SearchCatalogue(poster.toURI().toString(), noisyEnglish = true)
            val prosto = ReliableProvider(noisy, "ProstoPorno")
            check(prosto.search("girlfriend", 1).ids() == (1..MATCH_COUNT).toList())
            check(noisy.requests.toSet() == setOf("подруга" to 1, "girlfriend" to 1))
            val hamster = SearchCatalogue(poster.toURI().toString())
            check(
                ReliableProvider(hamster, "XHamster").search("girlfriend", 1).ids() ==
                    (1..MATCH_COUNT).toList()
            )
            check(hamster.requests == listOf("girlfriend" to 1))
            check(plugin.search("absent942", 1).let { it.items.isEmpty() && !it.hasNext })

            val slowCatalogue = SlowTranslationCatalogue(poster.toURI().toString())
            val slowCompanion = ReliableProvider(slowCatalogue, "Vpoisk")
            val fast = slowCompanion.search("подруга", 1)
            check(fast.ids() == (1..ORIGINAL_COUNT).toList() && fast.hasNext)
            val deferred = slowCompanion.search("подруга", 2)
            check(deferred.ids() == (FIRST_NEW_ID..TRANSLATED_END).toList() && !deferred.hasNext)
            check(slowCatalogue.translatedCalls.get() == 1)
            val noodleSource = SlowTranslationCatalogue(poster.toURI().toString())
            val noodle = ReliableProvider(noodleSource, "NoodleMagazine")
            check(noodle.search("подруга", 1).ids() == (1..ORIGINAL_COUNT).toList())
            check(noodleSource.translatedCalls.get() == 0)
            check(noodle.search("girlfriend", 1).ids() == (1..TRANSLATED_END).toList())
            val sparse =
                ReliableProvider(
                    SlowTranslationCatalogue(
                        poster.toURI().toString(),
                        requiresListingReview = true,
                    ),
                    "XHamster",
                )
            check(
                sparse.search("подруга", 1).ids() == listOf(1, 2) + (FIRST_NEW_ID..TRANSLATED_END)
            )
            val repeatSource = SlowTranslationCatalogue(poster.toURI().toString())
            val repeatSearch = ReliableProvider(repeatSource, "Vpoisk")
            check(repeatSearch.search("подруга", 1).ids() == (1..ORIGINAL_COUNT).toList())
            delay(REFRESH_WAIT_MS)
            check(repeatSearch.search("подруга", 1).ids() == (1..TRANSLATED_END).toList())
            check(repeatSource.translatedCalls.get() == 1)
            val overlap =
                ReliableProvider(OverlappingCatalogue(poster.toURI().toString()), "EPorner")
            check(
                overlap.search("подруга", 1).items.map { it.url.substringAfterLast('/') } ==
                    listOf("primary", "translated")
            )
            val fastStrict =
                ReliableProvider(
                    StrictCatalogue(poster.toURI().toString(), slowTail = true),
                    "EPorner",
                )
            val fastFirst = fastStrict.search("123", 1)
            check(fastFirst.ids().take(FAST_PREFIX) == (1..FAST_PREFIX).toList())
            val fastSecond =
                if (fastFirst.hasNext) fastStrict.search("123", 2).ids() else emptyList()
            check((fastFirst.ids() + fastSecond).sorted() == (1..STRICT_TOTAL).toList()) {
                "Initial search and continuation lost cards: ${fastFirst.ids()} + $fastSecond"
            }
            val strict = ReliableProvider(StrictCatalogue(poster.toURI().toString()))
            val strictFirst = strict.search("123", 1)
            val strictSecond =
                if (strictFirst.hasNext) strict.search("123", 2).ids() else emptyList()
            check((strictFirst.ids() + strictSecond).sorted() == (1..STRICT_TOTAL).toList())
        }
    } finally {
        poster.delete()
    }
}

internal fun testCategoryWithoutSearchResults() = runBlocking {
    val origin = "https://taxonomy.example"
    val provider =
        object :
            RussianProvider(
                SiteSpec(
                    id = "TaxonomyFixture",
                    title = "Catalogue",
                    origin = origin,
                    cards = ".clip",
                    link = "a[href]",
                    titleSelector = "a",
                    sections = emptyList(),
                    searchSections = listOf(Section("Парень", "/people/")),
                )
            ) {
            override suspend fun searchRequest(term: String) = PageRequest("$origin/search/")

            override suspend fun page(request: PageRequest): org.jsoup.nodes.Document {
                val document =
                    when (request.url) {
                        "$origin/people/" -> {
                            delay(SLOW_QUERY_MS)
                            """<aside hidden class="message">No results found</aside><div class="clip"><a href="/""" +
                                """video/32/">Related clip</a></div>"""
                        }
                        "$origin/video/32/" -> "<h1>Related clip</h1>"
                        else -> ""
                    }
                return org.jsoup.Jsoup.parse(document, request.url).apply {
                    if (request.url.endsWith("/search/")) attr("data-response-code", "404")
                }
            }
        }
    val api = ReliableProvider(provider)
    check(api.search("парень", 1).items.single().url == "$origin/video/32/")
    val missing = api.search("unmatched000", 1)
    check(missing.items.isEmpty() && !missing.hasNext)
}

internal fun testSmallSearchCache() = runBlocking {
    val poster = File.createTempFile("verified-search-poster", ".png")
    val origin = "https://small-search.example"
    val enabled = ContentPolicy.enabled
    var calls = 0
    val source =
        object : MainAPI(), SearchPolicy {
            override val translateQueries = false

            override suspend fun search(query: String, page: Int): SearchResponseList {
                calls++
                return newSearchResponseList(
                    listOf(
                        newMovieSearchResponse("A clip", "$origin/1", TvType.NSFW) {
                            posterUrl = poster.toURI().toString()
                        }
                    ),
                    false,
                )
            }

            override suspend fun load(url: String) =
                newMovieLoadResponse("A clip", url, TvType.NSFW, url)
        }
    try {
        val api = ReliableProvider(source)
        check(api.search("1", 1).items.single().posterUrl == poster.toURI().toString())
        check(api.search("1", 1).items.size == 1 && calls == 1)
        ContentPolicy.enabled = !enabled
        check(api.search("1", 1).items.size == 1 && calls == 2)
    } finally {
        ContentPolicy.enabled = enabled
        poster.delete()
    }
}

internal fun testSearchPageWindow() = runBlocking {
    val poster = File.createTempFile("search-window", ".png")
    val origin = "https://page-window.example"
    val loads = mutableListOf<Int>()
    val source =
        object : MainAPI(), SearchPolicy {
            override val translateQueries = false

            override suspend fun search(query: String, page: Int): SearchResponseList {
                loads += page
                if (query == "2" && page == 2) delay(SLOW_PAGE_MS)
                if (query == "3") {
                    if (page == 2) delay(FOLLOW_UP_MS)
                    val ids = if (page == 1) 1..2 else 2..SPARSE_END
                    return newSearchResponseList(
                        ids.map { id ->
                            newMovieSearchResponse("Video $id", "$origin/video/$id", TvType.NSFW) {
                                posterUrl = poster.toURI().toString()
                            }
                        },
                        page == 1,
                    )
                }
                val start = (page - 1) * PAGE_SIZE + 1
                val ids =
                    (if (page == 1) emptyList() else listOf(1)) + (start until start + PAGE_SIZE)
                return newSearchResponseList(
                    ids.map { id ->
                        newMovieSearchResponse("Video $id", "$origin/video/$id", TvType.NSFW) {
                            posterUrl = poster.toURI().toString()
                        }
                    },
                    page < SOURCE_PAGES,
                )
            }

            override suspend fun load(url: String) =
                newMovieLoadResponse("Video detail", url, TvType.NSFW, url)
        }
    try {
        val wrapped = ReliableProvider(source)
        fun SearchResponseList.ids() = items.map { it.url.substringAfterLast('/').toInt() }
        for (page in 1..WINDOW_SIZE) {
            val result = wrapped.search("1", page)
            val start = if (page == 1) 1 else page * PAGE_SIZE + 1
            check(result.ids() == (start..(page + 1) * PAGE_SIZE).toList())
        }
        val count = loads.size
        check(wrapped.search("1", 1).ids() == (1..TWO_PAGES).toList())
        check(wrapped.search("1", LATE_PAGE).ids() == (LATE_START..LATE_END).toList())
        check(loads.size == count)
        check(wrapped.search("1", 2).ids() == (THIRD_START..THIRD_END).toList())
        check(loads.size > count)
        val next = wrapped.search("1", SOURCE_PAGES)
        check(next.items.isEmpty() && !next.hasNext)
        val slowFirst = wrapped.search("2", 1)
        check(slowFirst.ids() == (1..PAGE_SIZE).toList() && slowFirst.hasNext)
        val slowSecond = wrapped.search("2", 2)
        check(slowSecond.ids() == (SECOND_PAGE_START..TWO_PAGES).toList() && slowSecond.hasNext)
        val sparse = wrapped.search("3", 1)
        check(
            sparse.ids().take(SPARSE_COUNT) == (1..SPARSE_COUNT).toList() &&
                sparse.ids().distinct() == sparse.ids()
        )

        val nativeLoads = mutableListOf<Int>()
        val native =
            object :
                RussianProvider(
                    SiteSpec(
                        id = "NativeWindow",
                        title = "Catalogue",
                        origin = origin,
                        cards = ".item",
                        link = "a",
                        titleSelector = "a",
                        sections = emptyList(),
                    )
                ) {
                override suspend fun searchRequest(term: String) =
                    PageRequest("$origin/search?page=1")

                override suspend fun page(request: PageRequest): org.jsoup.nodes.Document {
                    val number = request.url.substringAfterLast('=').toInt()
                    nativeLoads += number
                    val duplicate =
                        if (number == 1) ""
                        else """<div class="item"><a href="/video/1">Video one</a></div>"""
                    return org.jsoup.Jsoup.parse(
                        duplicate +
                            """<div class="item"><a href="/video/$number">Video $number</a></div>""" +
                            """<a rel="next" href="/search?page=${number + 1}">Next</a>""",
                        request.url,
                    )
                }
            }
        check(native.search("1", WINDOW_SIZE).ids() == listOf(WINDOW_SIZE))
        check(native.search("1", 1).ids() == listOf(1))
        check(nativeLoads.size == WINDOW_SIZE)
        check(native.search("1", 2).ids() == listOf(2))
        check(nativeLoads.size == PREFETCHED_COUNT)
        check(native.search("1", SOURCE_PAGES).ids() == listOf(SOURCE_PAGES))
        check(nativeLoads.last() == SOURCE_PAGES)
    } finally {
        poster.delete()
    }
}

internal fun testSparseProviderFillsFromNextSourcePage() = runBlocking {
    val poster = File.createTempFile("sparse-search", ".png")
    val origin = "https://sparse-fixture.example"
    val source =
        object : MainAPI(), SearchPolicy {
            override val translateQueries = false
            override val requiresListingReview = true
            override var lang = "en"
            override var mainUrl = origin
            override val mainPage = mainPageOf("/category/mystery/" to "Mystery")

            private fun card(id: Int) =
                newMovieSearchResponse("Video $id", "$origin/$id", TvType.NSFW) {
                    posterUrl = poster.toURI().toString()
                }

            override suspend fun getMainPage(
                page: Int,
                request: MainPageRequest,
            ): HomePageResponse =
                newHomePageResponse(request.name, listOf(card(1), card(EXTRA_ID)), hasNext = false)

            override suspend fun search(query: String, page: Int): SearchResponseList {
                val ids =
                    if (page == 1) listOf(1, 2, FIRST_BATCH_END)
                    else (SECOND_BATCH_START..SECOND_BATCH_END).toList()
                return newSearchResponseList(ids.map(::card), page == 1)
            }

            override suspend fun load(url: String): LoadResponse {
                if (url.endsWith("/2"))
                    throw com.lagradost.cloudstream3.ErrorLoadingException(
                        "Could not verify right now"
                    )
                return newMovieLoadResponse("Video detail", url, TvType.NSFW, url) {
                    if (url.endsWith("/3")) tags = listOf("scat")
                }
            }
        }
    try {
        val results = ReliableProvider(source, "HurtSex").search("mystery", 1).items
        check(
            results.map { it.url.substringAfterLast('/').toInt() } ==
                listOf(1) + (SECOND_BATCH_START..EXTRA_ID)
        )
    } finally {
        poster.delete()
    }
}

internal fun testConcurrentSearchReviews() = runBlocking {
    val lookups = AtomicInteger()
    val listingReady = CompletableDeferred<Unit>()
    val bothListed = AtomicInteger()
    val origin = "https://shared-review.example"
    val source = object : MainAPI(), SearchPolicy {
        override val translateQueries = false
        override val requiresSearchReview = true

        override suspend fun search(query: String, page: Int): SearchResponseList {
            if (bothListed.incrementAndGet() == 2) listingReady.complete(Unit)
            return newSearchResponseList(
                listOf(newMovieSearchResponse("Shared card", "$origin/video/1", TvType.NSFW) {}),
                false,
            )
        }

        override suspend fun load(url: String): LoadResponse {
            lookups.incrementAndGet()
            listingReady.await()
            delay(POSTER_DELAY_MS)
            return newMovieLoadResponse("Shared card", url, TvType.NSFW, url)
        }
    }
    val provider = ReliableProvider(source)
    val first = async { provider.search("first", 1) }
    val second = async { provider.search("second", 1) }
    check(first.await().items.single().url == second.await().items.single().url)
    check(lookups.get() == 1) { "Concurrent searches repeated the same card review" }
}

internal fun testStrictSearchSkipsUnverifiedCards() = runBlocking {
    val poster = File.createTempFile("strict-search", ".png")
    val origin = "https://strict-search.example"
    val source =
        object : MainAPI(), SearchPolicy {
            override val translateQueries = false
            override val requiresSearchReview = true

            override suspend fun search(query: String, page: Int): SearchResponseList =
                newSearchResponseList(
                    (1..REVIEW_TOTAL).map { id ->
                        newMovieSearchResponse("Video $id", "$origin/$id", TvType.NSFW) {
                            posterUrl = poster.toURI().toString()
                        }
                    },
                    false,
                )

            override suspend fun load(url: String): LoadResponse {
                val id = url.substringAfterLast('/').toInt()
                if (id == MISSING_ID) throw java.io.IOException("No detail response")
                return newMovieLoadResponse("Video $id", url, TvType.NSFW, url) {
                    if (id == BLOCKED_ID) tags = listOf("scat")
                    if (id == FINAL_ID) tags = listOf("дрочка члена")
                }
            }
        }
    try {
        val expected = (1..REVIEW_TOTAL).filterNot { it in BLOCKED_ID..MISSING_ID }
        for (provider in listOf("Xnxx", "TubeSafari")) {
            val api = ReliableProvider(source, provider)
            val first = api.search("videos", 1)
            val second = if (first.hasNext) api.search("videos", 2).items else emptyList()
            val items = first.items + second
            val ids = items.map { it.url.substringAfterLast('/').toInt() }
            check(ids.sorted() == expected) { "$provider unexpected strict search results: $ids" }
            check(items.all { it.posterUrl == poster.toURI().toString() })
        }

        val strip2 = ReliableProvider(source, "Strip2")
        val stripFirst = strip2.search("videos", 1)
        val stripSecond = if (stripFirst.hasNext) strip2.search("videos", 2).items else emptyList()
        val stripIds =
            (stripFirst.items + stripSecond).map { it.url.substringAfterLast('/').toInt() }
        check(stripIds.sorted() == (1..STRIP_VISIBLE).toList()) {
            "Strip2 leaked a blocked or unverified card: $stripIds"
        }
    } finally {
        poster.delete()
    }
}

internal fun testHomeCategoriesAndFirstPage() = runBlocking {
    testSplitHomeCursor()
    val calls = mutableListOf<Pair<String, Int>>()
    val source =
        object : MainAPI(), SearchPolicy {
            override var mainUrl = "https://catalogue.example"
            override val hasMainPage = true
            override val requiresListingReview = true
            override val mainPage = mainPageOf("/" to "Latest")

            override suspend fun getMainPage(
                page: Int,
                request: MainPageRequest,
            ): HomePageResponse {
                calls += request.data to page
                if (request.data == "/") throw IOException("Feed unavailable")
                val cards =
                    (1..HOME_CARD_COUNT).map { id ->
                        newMovieSearchResponse("Video $id", "$mainUrl/$page/$id", TvType.NSFW)
                    }
                return newHomePageResponse(request.name, cards, hasNext = page == 1)
            }

            override suspend fun load(url: String): LoadResponse =
                newMovieLoadResponse("Video", url, TvType.NSFW, url) {
                    if (url.endsWith("/2")) tags = listOf("scat")
                }
        }
    for (preserved in listOf("Domashka", "BdsmPorn", "NoodleMagazine")) {
        check(ReliableProvider(source, preserved).mainPage == source.mainPage)
    }

    val opening =
        ReliableProvider(
            object : MainAPI(), SearchPolicy {
                override var mainUrl = "https://opening.example"
                override val translateQueries = false

                override suspend fun getMainPage(page: Int, request: MainPageRequest) =
                    newHomePageResponse(
                        request.name,
                        listOf("blocked", "valid").map {
                            newMovieSearchResponse("Sample $it", "$mainUrl/$it", TvType.NSFW)
                        },
                        false,
                    )

                override suspend fun load(url: String) =
                    newMovieLoadResponse(
                        "Sample ${url.substringAfterLast('/')}",
                        url,
                        TvType.NSFW,
                        url,
                    ) {
                        if (url.endsWith("/blocked")) tags = listOf("asmr")
                    }

                override suspend fun search(query: String, page: Int) =
                    newSearchResponseList(emptyList(), false)
            },
            "Ebalka",
        )
    val openingItems =
        opening.getMainPage(1, MainPageRequest("Latest", "/", false))!!.items.single().list
    check(openingItems.single().url.endsWith("/valid"))
    check(opening.search("valid", 1).items.single().url == openingItems.single().url)
    check(opening.search("unknownword", 1).items.isEmpty())

    val api = ReliableProvider(source, "SickJunk")
    check(api.mainPage.count { it.data.startsWith("/category/") } >= MIN_CATEGORIES)
    val first = api.mainPage.first()
    val request = MainPageRequest(first.name, first.data, first.horizontalImages)
    val result = api.getMainPage(1, request)!!
    check(result.items.single().list.map { it.url.last() }.toSet() == setOf('1', '3'))
    check(api.getMainPage(1, request) == result)
    check(result.hasNext && calls == listOf(request.data to 1))
    check(api.getMainPage(1, MainPageRequest("Latest", "/", true))!!.items.isEmpty())
    check(calls.count { it.first == "/" } == 2)
    val peers = api.load(result.items.single().list.first().url).recommendations.orEmpty()
    check(peers.map { it.url } == listOf(result.items.single().list.last().url))
    val continuation = api.getMainPage(2, request)!!
    check(!continuation.hasNext && continuation.items.single().list.all { "/2/" in it.url })
}

private fun testLiteralCatalogueFallback() {
    val host = "https://ebalko.1bigboss.top"
    val spec =
        SiteSpec(
            "Ebalka",
            "Ebalka",
            host,
            ".card_video",
            "a[href]",
            ".card__title",
            emptyList(),
            searchContainer = "#list_videos_videos_list_search_result",
        )
    val listing =
        org.jsoup.Jsoup.parse(
            """
        <article class="card_video"><a href="/videos/71/fixture/">
        <img data-src="/covers/71.jpg"><span class="card__title">Всё готово</span></a></article>
        <article class="card_video"><a href="/videos/72/fixture/">
        <img src="/covers/72.jpg"><span class="card__title">Другой ролик</span></a></article>
        <a rel="next" href="/latest-videos/2/">Next</a>
    """
                .trimIndent(),
            "$host/latest-videos/",
        )
    val request = PageRequest("$host/search/?q=fixture")
    val result =
        checkNotNull(
            SearchListingEvidence.literalCatalogueResult(listing, spec, request.url, "Всё,")
        )
    val card = Metadata.searchCards(result, spec, request).single()
    check(card.url == "$host/videos/71/fixture/" && card.poster == "$host/covers/71.jpg")
    check(Pagination.next(result, request) == null)
    check(
        SearchListingEvidence.literalCatalogueResult(listing, spec, request.url, "qxzv947pkn") ==
            null
    )
}

private suspend fun testSplitHomeCursor() {
    val requests = mutableListOf<Int>()
    val source =
        object : MainAPI() {
            override var mainUrl = "https://split.example"

            override suspend fun load(url: String) =
                newMovieLoadResponse("Video", url, TvType.NSFW, url)

            override suspend fun getMainPage(
                page: Int,
                request: MainPageRequest,
            ): HomePageResponse {
                requests += page
                val ids = if (page == 1) 1..FINAL_ID else FINAL_ID + 1..PAGE_SIZE
                val cards =
                    ids.map { newMovieSearchResponse("Video $it", "$mainUrl/$it", TvType.NSFW) }
                return newHomePageResponse(request.name, cards, page == 1)
            }
        }
    val plugin = ReliableProvider(source, "Poebon")
    val request = MainPageRequest("Latest", "/", false)
    val opening = plugin.getMainPage(1, request)!!
    val tail = plugin.getMainPage(2, request)!!
    check(opening.hasNext && tail.hasNext && requests == listOf(1))
    val next = plugin.getMainPage(3, request)!!
    check(!next.hasNext && requests == listOf(1, 2))
    val ids =
        listOf(opening, tail, next)
            .flatMap { it.items.single().list }
            .map { it.url.substringAfterLast('/').toInt() }
    check(ids.sorted() == (1..PAGE_SIZE).toList())
}

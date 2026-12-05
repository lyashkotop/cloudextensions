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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

private class SearchCatalogue(private val poster: String, private val noisyEnglish: Boolean = false) : MainAPI() {
    override var lang = "ru"
    override var mainUrl = "https://catalogue.example"
    val requests = mutableListOf<Pair<String, Int>>()

    override suspend fun search(query: String, page: Int): SearchResponseList {
        requests += query to page
        val ids = when {
            query == "amateur" && page == 1 -> 1..47
            query == "amateur" && page == 2 -> 47..53
            query == "girlfriend" && noisyEnglish -> 90..90
            query == "подруга" || query == "girlfriend" -> 1..6
            else -> IntRange.EMPTY
        }
        val cards = ids.map { id ->
            newMovieSearchResponse("Video $id", "$mainUrl/$id", TvType.NSFW) { posterUrl = poster }
        }
        return newSearchResponseList(cards, query == "amateur" && page == 1)
    }

    override suspend fun load(url: String) = newMovieLoadResponse("Video ${url.substringAfterLast('/')}", url, TvType.NSFW, url)
}

private class StrictCatalogue(private val poster: String, private val slowTail: Boolean = false) : MainAPI(), SearchPolicy {
    override var lang = "ru"
    override var mainUrl = "https://strict.example"
    override val requiresListingReview = true
    private var attempts = 0

    override suspend fun search(query: String, page: Int): SearchResponseList =
        newSearchResponseList((1..24).map { id ->
            newMovieSearchResponse("Video $id", "$mainUrl/$id", TvType.NSFW) { posterUrl = poster }
        }, false)

    override suspend fun load(url: String): LoadResponse {
        val id = url.substringAfterLast('/')
        if (slowTail && id.toInt() > 7) delay(600)
        if (!slowTail && id == "8" && attempts++ == 0) throw IOException("Temporary unavailable details")
        return newMovieLoadResponse("Video $id", url, TvType.NSFW, url)
    }
}

private class OverlappingCatalogue(private val poster: String) : MainAPI(), SearchPolicy {
    override var lang = "ru"
    override var mainUrl = "https://overlap.example"
    override val requiresListingReview = true
    private val primaryReviewed = CompletableDeferred<Unit>()

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val id = if (query == "подруга") "primary" else {
            if (withTimeoutOrNull(1_000) { primaryReviewed.await() } == null) {
                return newSearchResponseList(emptyList(), false)
            }
            "translated"
        }
        return newSearchResponseList(listOf(newMovieSearchResponse("Video $id", "$mainUrl/$id", TvType.NSFW) {
            posterUrl = poster
        }), false)
    }

    override suspend fun load(url: String): LoadResponse {
        if (url.endsWith("/primary")) primaryReviewed.complete(Unit)
        return newMovieLoadResponse("Verified video", url, TvType.NSFW, url)
    }
}

private class SlowTranslationCatalogue(private val poster: String, override val requiresListingReview: Boolean = false) :
    MainAPI(), SearchPolicy {
    override var lang = "ru"
    override var mainUrl = "https://slow-companion.example"
    val translatedCalls = java.util.concurrent.atomic.AtomicInteger()

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val ids = when {
            page != 1 -> IntRange.EMPTY
            query == "подруга" -> 1..5
            query == "girlfriend" -> {
                translatedCalls.incrementAndGet()
                delay(3_300)
                4..9
            }
            else -> IntRange.EMPTY
        }
        return newSearchResponseList(ids.map { id ->
            newMovieSearchResponse("Video $id", "$mainUrl/$id", TvType.NSFW) { posterUrl = poster }
        }, false)
    }

    override suspend fun load(url: String): LoadResponse =
        newMovieLoadResponse("Verified video", url, TvType.NSFW, url) {
            if (requiresListingReview && url.substringAfterLast('/').toInt() in 3..5) tags = listOf("scat")
        }
}

private fun testNoodleSearchPosters(poster: File) = runBlocking {
    val image = poster.toURI().toString()
    val source = object : MainAPI(), NoodlePosterSource {
        override var lang = "ru"
        override var mainUrl = "https://noodle.example"

        override suspend fun search(query: String, page: Int): SearchResponseList {
            val ids = when (page) {
                1 -> 1..12
                2 -> 13..24
                else -> IntRange.EMPTY
            }
            return newSearchResponseList(ids.map {
                newMovieSearchResponse("Video $it", "$mainUrl/video/-42_$it/", TvType.NSFW)
            }, page == 1)
        }

        override suspend fun load(url: String): LoadResponse =
            newMovieLoadResponse("Video ${url.substringAfterLast('_').trimEnd('/')}", url, TvType.NSFW, url)

        override suspend fun posterPage(url: String): org.jsoup.nodes.Document = error("Unused")
        override suspend fun resolvePoster(url: String, poster: String?, headers: Map<String, String>): String {
            delay(25)
            return image
        }
    }
    val provider = ReliableProvider(source, "NoodleMagazine")
    val first = provider.search("4201", 1)
    check(first.items.size == 12 && first.hasNext)
    check(first.items.all { it.posterUrl == image })
    val second = provider.search("4201", 2)
    check(second.items.size == 12 && !second.hasNext)
    check(second.items.all { it.posterUrl == image })
    check(provider.search("4201", 2).items.all { it.posterUrl == image })
}

internal fun testSearchPaging() {
    testLiteralCatalogueFallback()
    val poster = File.createTempFile("search-poster", ".png")
    try {
        poster.writeBytes(java.util.Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aVp0AAAAASUVORK5CYII=",
        ))
        testNoodleSearchPosters(poster)
        val source = SearchCatalogue(poster.toURI().toString())
        val plugin = ReliableProvider(source)
        runBlocking {
            fun SearchResponseList.ids() = items.map { it.url.substringAfterLast('/').toInt() }

            val first = plugin.search("amateur", 1)
            check(first.ids() == (1..47).toList() && first.hasNext)
            check(first.items.take(3).all { it.posterUrl == poster.toURI().toString() })
            check("домашнее" to 1 in source.requests)

            check(source.requests.all { it.second == 1 })
            val second = plugin.search("amateur", 2)
            check(second.ids() == (48..53).toList() && !second.hasNext)
            check(source.requests.filter { it.first == "amateur" }.map { it.second } == listOf(1, 2))
            check(plugin.search("amateur", 2).ids() == second.ids())

            val previous = source.requests.size
            check(plugin.search("подруга", 1).items.size == 6)
            check(source.requests.drop(previous).toSet() == setOf("подруга" to 1, "girlfriend" to 1))
            val english = source.requests.size
            check(plugin.search("girlfriend", 1).ids() == (1..6).toList())
            check(source.requests.drop(english).toSet() == setOf("girlfriend" to 1, "подруга" to 1))
            val noisy = SearchCatalogue(poster.toURI().toString(), noisyEnglish = true)
            val prosto = ReliableProvider(noisy, "ProstoPorno")
            check(prosto.search("girlfriend", 1).ids() == (1..6).toList())
            check(noisy.requests.toSet() == setOf("подруга" to 1, "girlfriend" to 1))
            val hamster = SearchCatalogue(poster.toURI().toString())
            check(ReliableProvider(hamster, "XHamster").search("girlfriend", 1).ids() == (1..6).toList())
            check(hamster.requests == listOf("girlfriend" to 1))
            check(plugin.search("absent942", 1).let { it.items.isEmpty() && !it.hasNext })

            val slowCatalogue = SlowTranslationCatalogue(poster.toURI().toString())
            val slowCompanion = ReliableProvider(slowCatalogue, "Vpoisk")
            val fast = slowCompanion.search("подруга", 1)
            check(fast.ids() == (1..5).toList() && fast.hasNext)
            val deferred = slowCompanion.search("подруга", 2)
            check(deferred.ids() == (6..9).toList() && !deferred.hasNext)
            check(slowCatalogue.translatedCalls.get() == 1)
            val noodleSource = SlowTranslationCatalogue(poster.toURI().toString())
            val noodle = ReliableProvider(noodleSource, "NoodleMagazine")
            check(noodle.search("подруга", 1).ids() == (1..5).toList())
            check(noodleSource.translatedCalls.get() == 0)
            check(noodle.search("girlfriend", 1).ids() == (1..9).toList())
            val sparse = ReliableProvider(SlowTranslationCatalogue(poster.toURI().toString(), requiresListingReview = true), "XHamster")
            check(sparse.search("подруга", 1).ids() == listOf(1, 2, 6, 7, 8, 9))
            val repeatSource = SlowTranslationCatalogue(poster.toURI().toString())
            val repeatSearch = ReliableProvider(repeatSource, "Vpoisk")
            check(repeatSearch.search("подруга", 1).ids() == (1..5).toList())
            delay(700)
            check(repeatSearch.search("подруга", 1).ids() == (1..9).toList())
            check(repeatSource.translatedCalls.get() == 1)
            val overlap = ReliableProvider(OverlappingCatalogue(poster.toURI().toString()), "EPorner")
            check(overlap.search("подруга", 1).items.map { it.url.substringAfterLast('/') } == listOf("primary", "translated"))
            val fastStrict = ReliableProvider(StrictCatalogue(poster.toURI().toString(), slowTail = true), "EPorner")
            val fastFirst = fastStrict.search("123", 1)
            check(fastFirst.ids().take(7) == (1..7).toList())
            val fastSecond = if (fastFirst.hasNext) fastStrict.search("123", 2).ids() else emptyList()
            check((fastFirst.ids() + fastSecond).sorted() == (1..24).toList()) {
                "Initial search and continuation lost cards: ${fastFirst.ids()} + $fastSecond"
            }
            val strict = ReliableProvider(StrictCatalogue(poster.toURI().toString()))
            val strictFirst = strict.search("123", 1)
            val strictSecond = if (strictFirst.hasNext) strict.search("123", 2).ids() else emptyList()
            check((strictFirst.ids() + strictSecond).sorted() == (1..24).toList())
        }
    } finally {
        poster.delete()
    }
}

internal fun testCategoryWithoutSearchResults() = runBlocking {
    val origin = "https://taxonomy.example"
    val provider = object : RussianProvider(SiteSpec(
        id = "TaxonomyFixture", title = "Catalogue", origin = origin,
        cards = ".clip", link = "a[href]", titleSelector = "a",
        sections = emptyList(), searchSections = listOf(Section("Парень", "/people/")),
    )) {
        override suspend fun searchRequest(term: String) = PageRequest("$origin/search/")
        override suspend fun page(request: PageRequest): org.jsoup.nodes.Document {
            val document = when (request.url) {
                "$origin/people/" -> {
                    delay(2_000)
                    """<aside hidden class="message">No results found</aside><div class="clip"><a href="/video/32/">Related clip</a></div>"""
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
    val source = object : MainAPI(), SearchPolicy {
        override val translateQueries = false
        override suspend fun search(query: String, page: Int): SearchResponseList {
            calls++
            return newSearchResponseList(listOf(newMovieSearchResponse("A clip", "$origin/1", TvType.NSFW) {
                posterUrl = poster.toURI().toString()
            }), false)
        }

        override suspend fun load(url: String) = newMovieLoadResponse("A clip", url, TvType.NSFW, url)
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
    val source = object : MainAPI(), SearchPolicy {
        override val translateQueries = false

        override suspend fun search(query: String, page: Int): SearchResponseList {
            loads += page
            if (query == "2" && page == 2) delay(1_300)
            if (query == "3") {
                if (page == 2) delay(1_800)
                val ids = if (page == 1) 1..2 else 2..6
                return newSearchResponseList(ids.map { id ->
                    newMovieSearchResponse("Video $id", "$origin/video/$id", TvType.NSFW) {
                        posterUrl = poster.toURI().toString()
                    }
                }, page == 1)
            }
            val start = (page - 1) * 20 + 1
            val ids = (if (page == 1) emptyList() else listOf(1)) + (start..start + 19)
            return newSearchResponseList(ids.map { id ->
                newMovieSearchResponse("Video $id", "$origin/video/$id", TvType.NSFW) {
                    posterUrl = poster.toURI().toString()
                }
            }, page < 11)
        }

        override suspend fun load(url: String) = newMovieLoadResponse("Video detail", url, TvType.NSFW, url)
    }
    try {
        val wrapped = ReliableProvider(source)
        fun SearchResponseList.ids() = items.map { it.url.substringAfterLast('/').toInt() }
        for (page in 1..10) {
            val result = wrapped.search("1", page)
            val start = if (page == 1) 1 else page * 20 + 1
            check(result.ids() == (start..(page + 1) * 20).toList())
        }
        val count = loads.size
        check(wrapped.search("1", 1).ids() == (1..40).toList())
        check(wrapped.search("1", 9).ids() == (181..200).toList())
        check(loads.size == count)
        check(wrapped.search("1", 2).ids() == (41..60).toList())
        check(loads.size > count)
        val next = wrapped.search("1", 11)
        check(next.items.isEmpty() && !next.hasNext)
        val slowFirst = wrapped.search("2", 1)
        check(slowFirst.ids() == (1..20).toList() && slowFirst.hasNext)
        val slowSecond = wrapped.search("2", 2)
        check(slowSecond.ids() == (21..40).toList() && slowSecond.hasNext)
        val sparse = wrapped.search("3", 1)
        check(sparse.ids().take(5) == (1..5).toList() && sparse.ids().distinct() == sparse.ids())

        val nativeLoads = mutableListOf<Int>()
        val native = object : RussianProvider(SiteSpec(
            id = "NativeWindow", title = "Catalogue", origin = origin,
            cards = ".item", link = "a", titleSelector = "a", sections = emptyList(),
        )) {
            override suspend fun searchRequest(term: String) = PageRequest("$origin/search?page=1")

            override suspend fun page(request: PageRequest): org.jsoup.nodes.Document {
                val number = request.url.substringAfterLast('=').toInt()
                nativeLoads += number
                val duplicate = if (number == 1) "" else """<div class="item"><a href="/video/1">Video one</a></div>"""
                return org.jsoup.Jsoup.parse(
                    duplicate + """<div class="item"><a href="/video/$number">Video $number</a></div>""" +
                        """<a rel="next" href="/search?page=${number + 1}">Next</a>""",
                    request.url,
                )
            }
        }
        check(native.search("1", 10).ids() == listOf(10))
        check(native.search("1", 1).ids() == listOf(1))
        check(nativeLoads.size == 10)
        check(native.search("1", 2).ids() == listOf(2))
        check(nativeLoads.size == 12)
        check(native.search("1", 11).ids() == listOf(11))
        check(nativeLoads.last() == 11)
    } finally {
        poster.delete()
    }
}

internal fun testSparseProviderFillsFromNextSourcePage() = runBlocking {
    val poster = File.createTempFile("sparse-search", ".png")
    val origin = "https://sparse-fixture.example"
    val source = object : MainAPI(), SearchPolicy {
        override val translateQueries = false
        override val requiresListingReview = true
        override var lang = "en"
        override var mainUrl = origin
        override val mainPage = mainPageOf("/category/mystery/" to "Mystery")

        private fun card(id: Int) = newMovieSearchResponse("Video $id", "$origin/$id", TvType.NSFW) {
            posterUrl = poster.toURI().toString()
        }

        override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
            newHomePageResponse(request.name, listOf(card(1), card(9)), hasNext = false)

        override suspend fun search(query: String, page: Int): SearchResponseList {
            val ids = if (page == 1) listOf(1, 2, 3) else (4..8).toList()
            return newSearchResponseList(ids.map(::card), page == 1)
        }

        override suspend fun load(url: String): LoadResponse {
            if (url.endsWith("/2")) throw com.lagradost.cloudstream3.ErrorLoadingException("Could not verify right now")
            return newMovieLoadResponse("Video detail", url, TvType.NSFW, url) {
                if (url.endsWith("/3")) tags = listOf("scat")
            }
        }
    }
    try {
        val results = ReliableProvider(source, "HurtSex").search("mystery", 1).items
        check(results.map { it.url.substringAfterLast('/').toInt() } == listOf(1, 4, 5, 6, 7, 8, 9))
    } finally {
        poster.delete()
    }
}

internal fun testStrictSearchSkipsUnverifiedCards() = runBlocking {
    val poster = File.createTempFile("strict-search", ".png")
    val origin = "https://strict-search.example"
    val source = object : MainAPI(), SearchPolicy {
        override val translateQueries = false
        override val requiresSearchReview = true

        override suspend fun search(query: String, page: Int): SearchResponseList =
            newSearchResponseList((1..12).map { id ->
                newMovieSearchResponse("Video $id", "$origin/$id", TvType.NSFW) {
                    posterUrl = poster.toURI().toString()
                }
            }, false)

        override suspend fun load(url: String): LoadResponse {
            val id = url.substringAfterLast('/').toInt()
            if (id == 11) throw java.io.IOException("No detail response")
            return newMovieLoadResponse("Video $id", url, TvType.NSFW, url) {
                if (id == 10) tags = listOf("scat")
                if (id == 12) tags = listOf("дрочка члена")
            }
        }
    }
    try {
        val api = ReliableProvider(source, "Xnxx")
        val first = api.search("videos", 1)
        val second = if (first.hasNext) api.search("videos", 2).items else emptyList()
        val ids = (first.items + second).map { it.url.substringAfterLast('/').toInt() }
        check(ids.toSet() == (1..12).filterNot { it in 10..11 }.toSet()) { "Unexpected strict search results: $ids" }
        check(ids.size == 10)

        val strip2 = ReliableProvider(source, "Strip2")
        val stripFirst = strip2.search("videos", 1)
        val stripSecond = if (stripFirst.hasNext) strip2.search("videos", 2).items else emptyList()
        val stripIds = (stripFirst.items + stripSecond).map { it.url.substringAfterLast('/').toInt() }
        check(stripIds.sorted() == (1..9).toList()) { "Strip2 leaked a blocked or unverified card: $stripIds" }
    } finally {
        poster.delete()
    }
}

internal fun testHomeCategoriesAndFirstPage() = runBlocking {
    val calls = mutableListOf<Pair<String, Int>>()
    val source = object : MainAPI(), SearchPolicy {
        override var mainUrl = "https://catalogue.example"
        override val hasMainPage = true
        override val requiresListingReview = true
        override val mainPage = mainPageOf("/" to "Latest")

        override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
            calls += request.data to page
            if (request.data == "/") throw IOException("Feed unavailable")
            val cards = (1..3).map { id -> newMovieSearchResponse("Video $id", "$mainUrl/$page/$id", TvType.NSFW) }
            return newHomePageResponse(request.name, cards, hasNext = page == 1)
        }

        override suspend fun load(url: String): LoadResponse = newMovieLoadResponse("Video", url, TvType.NSFW, url) {
            if (url.endsWith("/2")) tags = listOf("scat")
        }
    }
    for (preserved in listOf("Domashka", "BdsmPorn", "NoodleMagazine")) {
        check(ReliableProvider(source, preserved).mainPage == source.mainPage)
    }

    val api = ReliableProvider(source, "SickJunk")
    check(api.mainPage.count { it.data.startsWith("/category/") } >= 10)
    val first = api.mainPage.first()
    val request = MainPageRequest(first.name, first.data, first.horizontalImages)
    val result = api.getMainPage(1, request)!!
    check(result.items.single().list.map { it.url.last() }.toSet() == setOf('1', '3'))
    check(api.getMainPage(1, request) == result)
    check(result.hasNext && calls == listOf(request.data to 1))
    check(api.getMainPage(1, MainPageRequest("Latest", "/", true))!!.items.isEmpty())
    val continuation = api.getMainPage(2, request)!!
    check(!continuation.hasNext && continuation.items.single().list.all { "/2/" in it.url })
}

private fun testLiteralCatalogueFallback() {
    val host = "https://ebalko.1bigboss.top"
    val spec = SiteSpec("Ebalka", "Ebalka", host, ".card_video", "a[href]", ".card__title", emptyList(),
        searchContainer = "#list_videos_videos_list_search_result")
    val listing = org.jsoup.Jsoup.parse("""
        <article class="card_video"><a href="/videos/71/fixture/">
        <img data-src="/covers/71.jpg"><span class="card__title">Всё готово</span></a></article>
        <article class="card_video"><a href="/videos/72/fixture/">
        <img src="/covers/72.jpg"><span class="card__title">Другой ролик</span></a></article>
        <a rel="next" href="/latest-videos/2/">Next</a>
    """.trimIndent(), "$host/latest-videos/")
    val request = PageRequest("$host/search/?q=fixture")
    val result = checkNotNull(SearchListingEvidence.literalCatalogueResult(listing, spec, request.url, "Всё,"))
    val card = Metadata.searchCards(result, spec, request).single()
    check(card.url == "$host/videos/71/fixture/" && card.poster == "$host/covers/71.jpg")
    check(Pagination.next(result, request) == null)
    check(SearchListingEvidence.literalCatalogueResult(listing, spec, request.url, "qxzv947pkn") == null)
}

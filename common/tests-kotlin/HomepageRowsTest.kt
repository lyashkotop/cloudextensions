package com.cloudextensions.russian

import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import kotlinx.coroutines.runBlocking

internal fun testHomepageRows() = runBlocking {
    val first = MainPageRequest("Latest", "/latest", false)
    val second = MainPageRequest("Popular", "/popular", false)
    val cardFactory = object : MainAPI() { override var mainUrl = "https://homepage.example" }
    fun row(name: String, vararg titles: String) = HomePageList(name, titles.map { title ->
        cardFactory.newMovieSearchResponse(title, "https://homepage.example/" + title.replace(' ', '-'), TvType.NSFW)
    })
    fun source(withBackup: Boolean = true, load: (Int, MainPageRequest) -> HomePageResponse): MainAPI = object : MainAPI() {
        override var mainUrl = "https://homepage.example"
        override val hasMainPage = true
        override val mainPage = if (withBackup) mainPageOf("/latest" to "Latest", "/popular" to "Popular")
            else mainPageOf("/latest" to "Latest")
        override suspend fun getMainPage(page: Int, request: MainPageRequest) = load(page, request)
    }

    val mixed = ReliableProvider(source { _, _ ->
        newHomePageResponse(listOf(row("Latest", "Example item"), row("Empty"), row("Hidden", "SCAT example")), true)
    }).getMainPage(1, first)
    check(mixed.items.single().name == "Latest" && mixed.hasNext)

    val alternate = ReliableProvider(source { _, request ->
        newHomePageResponse(row(request.name, if (request.data == first.data) "SCAT example" else "Backup item"), false)
    }).getMainPage(1, first)
    check(alternate.items.single().name == "Popular" && !alternate.hasNext)

    val later = ReliableProvider(source(withBackup = false) { page, _ ->
        if (page == 1) newHomePageResponse(row("Latest"), true)
        else newHomePageResponse(row("Latest", "Older item"), false)
    }).getMainPage(1, first)
    check(later.items.single().list.single().name == "Older item" && !later.hasNext)

    var online = true
    val recovering = ReliableProvider(source(withBackup = false) { _, _ ->
        newHomePageResponse(if (online) row("Latest", "Cached item") else row("Latest"), false)
    })
    check(recovering.getMainPage(1, first).items.single().list.isNotEmpty())
    online = false
    check(recovering.getMainPage(1, first).items.single().list.single().name == "Cached item")

    var backupOnline = true
    val recoveringAlternate = ReliableProvider(source { _, request ->
        val cards = if (backupOnline && request.data == second.data) row(request.name, "Previously loaded item")
            else row(request.name)
        newHomePageResponse(cards, false)
    })
    check(recoveringAlternate.getMainPage(1, second).items.single().list.isNotEmpty())
    backupOnline = false
    check(recoveringAlternate.getMainPage(1, first).items.single().name == "Popular")

    var attemptedBackup = false
    val blocked = ReliableProvider(source { _, request ->
        if (request.data != first.data) attemptedBackup = true
        throw ErrorLoadingException("HTTP 403: homepage")
    })
    check(runCatching { blocked.getMainPage(1, first) }.exceptionOrNull()?.message == "HTTP 403: homepage")
    check(!attemptedBackup)

    val empty = ReliableProvider(source { _, request -> newHomePageResponse(row(request.name), false) })
    check(runCatching { empty.getMainPage(1, first) }.exceptionOrNull() is ErrorLoadingException)
    check(empty.getMainPage(1, second).let { it.items.isEmpty() && !it.hasNext })
    check(empty.getMainPage(2, first).let { it.items.isEmpty() && !it.hasNext })
}

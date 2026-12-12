import com.cloudextensions.russian.ContentPolicy
import com.cloudextensions.russian.ReliableProvider
import com.cloudextensions.sites.BdsmPornProvider
import com.lagradost.cloudstream3.MainPageRequest
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jsoup.Jsoup

fun main(args: Array<String>) {
    val titles =
        mapOf(
            1 to "Порка, первый пример",
            2 to "Порка, второй пример",
            3 to "Обсуждают порку",
            4 to "Выпороли за опоздание",
            5 to "История о порке",
            6 to "Рассказ о порке",
            7 to "Пример о порке",
            8 to "Беседа перед поркой",
            9 to "Ещё одна порка",
            10 to "Порка, десятый пример",
            88 to "Ролик про порок",
            89 to "Порка, посторонняя рекомендация",
            90 to "Порка в трендах",
            91 to "Порка, проверка скрытого тега",
            92 to "Порка, временно недоступная карточка",
            93 to "Голые — пример совпадения",
            94 to "Похожее видео из карточки",
            95 to "Ещё одно похожее видео",
            96 to "Совпадение только по тегу",
        ) + (100..112).associateWith { "Похожее видео $it" }
    val workers = Executors.newFixedThreadPool(12)
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.executor = workers
    val requested = ConcurrentHashMap.newKeySet<Pair<String, Int>>()
    val homeRequests = ConcurrentHashMap.newKeySet<Pair<String, Int>>()
    val mode = args.first()
    fun cards(vararg ids: Int) =
        ids.joinToString("") { id ->
            val tag = if (id == 96) """<span data-tag="порка"></span>""" else ""
            """<div class="video"><a href="/video/$id"><h3><span class="title">""" +
                """${titles.getValue(id)}</span></h3>$tag</a></div>"""
        }
    fun pager(path: String, next: Int) = """<a class="pagenav" href="$path?page=$next">$next</a>"""
    fun search(results: String, controls: String = "") =
        """<div class="search-result-native">$results</div>$controls<section class="related">${cards(89)}</section>"""
    server.createContext("/") { call ->
        val params =
            call.requestURI.query.orEmpty().split('&').associate {
                it.substringBefore('=') to it.substringAfter('=', "")
            }
        val page = params["page"]?.toIntOrNull() ?: 1
        val query = params["q"].orEmpty()
        val path = call.requestURI.path
        if (path == "/search") requested.add(query to page)
        if (mode == "home") homeRequests.add(path to page)
        val body =
            when {
                mode == "home" && path.startsWith("/video/") -> ""
                path.startsWith("/video/") -> {
                    val id = path.substringAfterLast('/').toInt()
                    val tags =
                        if (id == 91)
                            """<div class="description"><div class="tags">""" +
                                """<a href="/tag/hentai">hentai</a></div></div>"""
                        else ""
                    val similar =
                        if (id == 93)
                            """<div class="video-page"><div class="videos-page">""" +
                                """${cards(93, 94, 95, 94, *(100..112).toList().toIntArray())}</div></div>"""
                        else ""
                    """<div class="video-header"><h1>${titles.getValue(id)}</h1></div>$tags$similar"""
                }
                path == "/search" && mode == "archive" && query == "парень" -> {
                    val snapshot = Jsoup.parse(java.io.File(args[1]).readText())
                    snapshot.select("script,iframe").remove()
                    snapshot.select(".search-page .no-results").remove()
                    snapshot.outerHtml()
                }
                path == "/search" && mode == "sparse" && query == "голая" -> search(cards(93))
                path == "/search" && query != "порка" ->
                    search("") +
                        """<div class="search-page"><div class="no-results">Nothing found</div></div>"""
                path == "/search" && mode == "native" ->
                    when (page) {
                        1 -> search(cards(1, 2, 92), pager("/videos", 2) + pager("/search", 2))
                        2 -> search(cards(88, 2), pager("/search", 3))
                        3 -> search(cards(2, 3, 4, 5, 6, 7, 8, 91), pager("/search", 4))
                        4 -> search(cards(9), pager("/search", 5))
                        5 -> search(cards(10))
                        else -> search("")
                    }
                path == "/search" && mode == "feed" ->
                    """<div class="search-page"><div class="videos-page">${cards(1)}</div>
                <div class="videos-page trending">${cards(90)}</div></div>"""
                path == "/videos/feed" && mode == "feed" -> cards(96, 88, 1)
                path == "/search" -> search(cards(1, 2))
                path == "/videos" && mode == "home" ->
                    when (page) {
                        1 ->
                            cards(1).replace("<h3>", """<img src="/cover.jpg"><h3>""") +
                                cards(91)
                                    .replace("<h3>", """<span data-tag="hentai"></span><h3>""") +
                                pager(path, 2)
                        else -> cards(2)
                    }
                path == "/sadomaso" && mode == "home" -> {
                    Thread.sleep(3_100)
                    cards(2)
                }
                path == "/videos/trending" && mode == "catalogue" -> cards(90)
                path == "/spanking" && mode == "catalogue" ->
                    when (page) {
                        1 -> cards(88) + pager(path, 2)
                        2 -> cards(2, 3) + pager(path, 3)
                        3 -> cards(4, 5, 6, 7, 8, 91)
                        else -> ""
                    }
                else -> "<h1>Раздел</h1>"
            }.encodeToByteArray()
        call.responseHeaders.set("Content-Type", "text/html; charset=utf-8")
        val code =
            when {
                mode == "home" && path.startsWith("/video/") -> 403
                mode == "home" && path == "/videos/trending" -> 403
                path == "/video/92" -> 503
                else -> 200
            }
        call.sendResponseHeaders(code, body.size.toLong())
        call.responseBody.use { it.write(body) }
    }
    var status = 0
    try {
        server.start()
        ContentPolicy.enabled = mode != "archive"
        runBlocking {
            withTimeout(14_000) {
                val raw =
                    BdsmPornProvider().apply { mainUrl = "http://127.0.0.1:${server.address.port}" }
                if (mode == "archive") {
                    val saved = raw.search("парень", 1)
                    println("saved results=${saved.items.size}")
                    check(saved.items.size > 2)
                    return@withTimeout
                }
                if (mode == "feed") {
                    val first = raw.search("порка", 1)
                    check(
                        first.items.map { it.url.substringAfterLast('/') } == listOf("1", "96") &&
                            !first.hasNext
                    )
                    val empty = raw.search("qxzv947pkn", 1)
                    check(empty.items.isEmpty() && !empty.hasNext)
                    println("PASS real search grid, source tag, pagination and no-match")
                    return@withTimeout
                }
                val api = ReliableProvider(raw)
                if (mode == "home") {
                    fun section(path: String) =
                        api.mainPage
                            .single { it.data == path }
                            .let { MainPageRequest(it.name, it.data, api.sequentialMainPage) }
                    check(api.mainPage.size == 8 && api.mainPage.first().data == "/videos")
                    val first = api.getMainPage(1, section("/videos"))!!
                    val live = first.items.single().list.single()
                    check(
                        first.hasNext &&
                            live.url.endsWith("/video/1") &&
                            live.posterUrl?.endsWith("/cover.jpg") == true
                    )
                    val second = api.getMainPage(2, section("/videos"))!!
                    check(
                        !second.hasNext &&
                            second.items.single().list.single().url.endsWith("/video/2")
                    )

                    val trending = section("/videos/trending")
                    val archived = api.getMainPage(1, trending)!!
                    check(archived.hasNext && archived.items.single().list.size == 24)
                    val saved = archived.items.single().list.first()
                    val detail = checkNotNull(api.load(saved.url))
                    check(detail.name == saved.name)
                    val related = detail.recommendations.orEmpty().map { it.url }
                    check(
                        related.isNotEmpty() &&
                            saved.url !in related &&
                            related == related.distinct()
                    )
                    check(raw.savedVideo(live.url) == null)
                    check(raw.savedVideo(saved.url.replace("127.0.0.1", "example.test")) == null)
                    val continuation = api.getMainPage(2, trending)!!.items.single().list
                    check(continuation.isNotEmpty() && (trending.data to 2) !in homeRequests)
                    check(
                        continuation.none { item ->
                            archived.items.single().list.any { it.url == item.url }
                        }
                    )

                    for (path in listOf("/bondage", "/sadomaso")) {
                        val category =
                            api.getMainPage(1, section(path))!!.items.single().list.single()
                        check(raw.isOfflineCategory(category.url))
                    }
                    val directory = api.getMainPage(1, section("/categories"))!!.items.single().list
                    check(directory.size == 194 && directory.all { raw.isOfflineCategory(it.url) })
                    check(api.load(directory.first().url)?.name == directory.first().name)
                    check(homeRequests.none { it.first == "/categories" })
                    println(
                        "PASS live home, covers, filtering, pagination, archive on 403/empty/timeout, category " +
                            "directory"
                    )
                    return@withTimeout
                }
                if (mode == "sparse") {
                    val result = api.search("голая", 1)
                    val ids = result.items.map { it.url.substringAfterLast('/').toInt() }
                    check(ids == listOf(93, 94, 95) + (100..112)) {
                        "Expected the match followed by all unique related videos, got $ids"
                    }
                    println("PASS one search match followed by all 15 detail recommendations")
                    return@withTimeout
                }
                val first = api.search("порка", 1)
                val ids = first.items.map { it.url.substringAfterLast('/').toInt() }
                println("$mode first=$ids hasNext=${first.hasNext}")
                if (mode == "native") {
                    check(ids == (1..9).toList()) {
                        "Expected nine unique ordered matches, got $ids"
                    }
                    check(
                        first.hasNext && ("порка" to 4) in requested && ("порка" to 5) !in requested
                    )
                    val following = api.search("порка", 2)
                    check(
                        following.items.map { it.url.substringAfterLast('/') } == listOf("10") &&
                            !following.hasNext
                    )
                } else {
                    check(ids == (1..8).toList() + 88 && first.hasNext) {
                        "Expected direct matches followed by the category, got $ids"
                    }
                }
                val empty = api.search("qxzv947pkn", 1)
                println("$mode empty=${empty.items.size} hasNext=${empty.hasNext}")
                check(empty.items.isEmpty() && !empty.hasNext)
            }
        }
    } catch (error: Throwable) {
        System.err.println(error.stackTraceToString())
        status = 1
    } finally {
        server.stop(0)
        workers.shutdownNow()
    }
    kotlin.system.exitProcess(status)
}

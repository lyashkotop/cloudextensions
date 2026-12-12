import com.cloudextensions.russian.ReliableProvider
import com.cloudextensions.russian.SearchPolicy
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

private const val LAST_ID = 15
private const val UNAVAILABLE_ID = 3
private const val FILTERED_ID = 10
private const val DETAIL_DELAY_MS = 30L
private const val FIRST_CALLS = 14
private const val SLOW_COUNT = 12
private const val SLOW_DELAY_MS = 1_300L
private const val FIRST_SIZE = 4
private const val LAST_PAGE = 6
private const val FINAL_GROUP = 3

class SearchPrefixTest : MainAPI() {
    override var lang = "en"
    var calls = 0

    override suspend fun search(query: String, page: Int): SearchResponseList =
        newSearchResponseList(
            (0..LAST_ID).map {
                newMovieSearchResponse("clip$it", "https://example.org/$it", TvType.NSFW)
            },
            false,
        )

    override suspend fun load(url: String): LoadResponse {
        calls++
        delay(DETAIL_DELAY_MS)
        val id = url.substringAfterLast('/').toInt()
        if (id == UNAVAILABLE_ID) throw IOException("unavailable metadata")
        val title = if (id == 1) "cuckold" else "clip$id full title"
        return newMovieLoadResponse(title, url, TvType.NSFW, url) {
            tags = if (id == 2 || id == FILTERED_ID) listOf("trans") else emptyList()
            plot = "Watch this video on Example."
        }
    }
}

private class PagedSource(private val slow: Boolean = false) : MainAPI(), SearchPolicy {
    override var lang = "en"
    override val translateQueries = false
    val requestedPages = mutableListOf<Int>()

    override suspend fun search(query: String, page: Int): SearchResponseList {
        requestedPages += page
        val ids =
            when {
                slow -> (1..SLOW_COUNT).toList()
                page == 1 -> (1..FIRST_SIZE).toList()
                else -> listOf(page + FIRST_SIZE - 1)
            }
        return newSearchResponseList(
            ids.map {
                newMovieSearchResponse("Result $it", "https://example.net/clip/$it", TvType.NSFW)
            },
            !slow && page < LAST_PAGE,
        )
    }

    override suspend fun load(url: String): LoadResponse {
        if (slow) delay(SLOW_DELAY_MS)
        return newMovieLoadResponse("Result " + url.substringAfterLast('/'), url, TvType.NSFW, url)
    }
}

fun main() = runBlocking {
    val raw = SearchPrefixTest()
    val api = ReliableProvider(raw)
    val query = "three safe words"
    val result = api.search(query, 1)
    val ids = result.items.map { it.url.substringAfterLast('/').toInt() }
    check(ids == (0..LAST_ID).filterNot { it in 1..UNAVAILABLE_ID || it == FILTERED_ID })
    check(raw.calls == FIRST_CALLS)
    check(result.items.first().name == "clip0 full title")
    api.search(query, 1)
    check(raw.calls == FIRST_CALLS + 1)
    val detail = api.load(result.items.first().url)
    check(raw.calls == FIRST_CALLS + 1)
    check(detail.plot.isNullOrBlank())
    println(
        "PASS strict visible ten: ordered results, title and tag checks, unavailable details, and cache"
    )

    val slow = ReliableProvider(PagedSource(slow = true))
    fun SearchResponseList.ids() = items.map { it.url.substringAfterLast('/').toInt() }
    check(slow.search(query, 1).ids() == (1..SLOW_COUNT).toList())

    val paged = PagedSource()
    val expanded = ReliableProvider(paged)
    check(expanded.search(query, 1).ids() == (1..FIRST_SIZE).toList())
    val second = expanded.search(query, 2)
    check(second.ids() == (FIRST_SIZE + 1..FIRST_SIZE * 2).toList() && second.hasNext)
    check(expanded.search(query, 2).ids() == second.ids())
    val third = expanded.search(query, FINAL_GROUP)
    check(third.ids() == listOf(FIRST_SIZE + LAST_PAGE - 1) && !third.hasNext)
    check(paged.requestedPages == (1..LAST_PAGE).toList())
    println(
        "PASS queued reviews and grouped follow-up pages preserve order and the upstream cursor"
    )
}

import com.cloudextensions.russian.ReliableProvider
import com.cloudextensions.russian.SearchPolicy
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

private const val RESULTS_PER_LANGUAGE = 6
private const val DETAIL_DELAY_MS = 10L
private const val FIRST_BATCH = 4

private class BilingualSite : MainAPI(), SearchPolicy {
    override var lang = "ja"
    override val requiresListingReview = true
    val checked = mutableListOf<String>()

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val prefix =
            when (query) {
                "подруга" -> "original"
                "girlfriend" -> "translated"
                else -> return newSearchResponseList(emptyList(), false)
            }
        val ids = listOf("shared") + (1..RESULTS_PER_LANGUAGE).map { "$prefix-$it" }
        return newSearchResponseList(
            ids.map { newMovieSearchResponse(it, "https://example.org/$it", TvType.NSFW) },
            false,
        )
    }

    override suspend fun load(url: String): LoadResponse {
        val id = url.substringAfterLast('/')
        checked += id
        delay(DETAIL_DELAY_MS)
        return newMovieLoadResponse(id, url, TvType.NSFW, url) {
            if (id == "translated-2") tags = listOf("asmr")
        }
    }
}

fun main() = runBlocking {
    val site = BilingualSite()
    val cards = ReliableProvider(site).search("подруга", 1).items
    val ids = cards.map { it.url.substringAfterLast('/') }
    check(site.checked.take(FIRST_BATCH).any { it.startsWith("translated-") })
    check(
        ids ==
            listOf("shared") +
                (1..RESULTS_PER_LANGUAGE).map { "original-$it" } +
                (1..RESULTS_PER_LANGUAGE).filterNot { it == 2 }.map { "translated-$it" }
    )
    println(
        "PASS shared detail budget, original order, unique translated results and tag filtering"
    )
}

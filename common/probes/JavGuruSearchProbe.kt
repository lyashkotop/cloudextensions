import com.cloudextensions.russian.AdaptedProvider
import com.cloudextensions.russian.ReliableProvider
import com.jacekun.JavGuru
import com.lagradost.cloudstream3.app
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

private const val IMAGE_CONCURRENCY = 4
private const val CALL_SECONDS = 10L
private const val JPEG_SOI = 40
private const val NS_PER_MILLISECOND = 1000000

fun main(args: Array<String>) = runBlocking {
    val api = ReliableProvider(AdaptedProvider(JavGuru()))
    val output = JSONArray()
    val gate = Semaphore(IMAGE_CONCURRENCY)
    for (query in listOf("guy", "woman")) for (page in 1..2) {
        val start = System.nanoTime()
        val cards = api.search(query, page).items
        check(cards.isNotEmpty())
        check(
            cards.all { it.posterUrl?.startsWith("https://jav.guru/wp-content/uploads/") == true }
        )
        val images =
            cards
                .map { card ->
                    async(Dispatchers.IO) {
                        gate.withPermit {
                            val b =
                                okhttp3.Request.Builder()
                                    .url(card.posterUrl!!)
                                    .header("Range", "bytes=0-31")
                            for ((k, v) in card.posterHeaders.orEmpty()) b.header(k, v)
                            app.baseClient
                                .newBuilder()
                                .callTimeout(CALL_SECONDS, java.util.concurrent.TimeUnit.SECONDS)
                                .build()
                                .newCall(b.build())
                                .execute()
                                .use { r ->
                                    val bytes = r.body?.source()?.readByteArray(2) ?: byteArrayOf()
                                    check(r.isSuccessful)
                                    check(r.header("Content-Type").orEmpty().startsWith("image/"))
                                    check(
                                        bytes.size == 2 &&
                                            bytes[0] == (-1).toByte() &&
                                            bytes[1] == (-JPEG_SOI).toByte()
                                    )
                                    r.code
                                }
                        }
                    }
                }
                .awaitAll()
        val row =
            JSONObject()
                .put("query", query)
                .put("page", page)
                .put("cards", cards.size)
                .put("verifiedImages", images.size)
                .put("http", JSONArray(images.distinct()))
                .put("milliseconds", (System.nanoTime() - start) / NS_PER_MILLISECOND)
        println("RESULT " + row)
        output.put(row)
        if (query == "guy" && page == 1) {
            val detail = api.load(cards.first().url)
            check(detail.posterUrl == cards.first().posterUrl)
            println("DETAIL retained origin preview")
        }
    }
    File(args.firstOrNull() ?: "javguru-search-live.json").writeText(output.toString(2))
}

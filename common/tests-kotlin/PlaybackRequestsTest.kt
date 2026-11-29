package com.cloudextensions.russian

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import org.jsoup.Jsoup

internal fun testPlaybackRequests() = runBlocking {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val misses = AtomicInteger()
    val temporary = AtomicInteger()
    server.createContext("/missing.mp4") { req ->
        misses.incrementAndGet()
        req.sendResponseHeaders(404, -1)
        req.close()
    }
    server.createContext("/retry.mp4") { req ->
        val initial = temporary.incrementAndGet() == 1
        val body = byteArrayOf(0, 0, 0, 32) + "ftypisom".encodeToByteArray()
        req.responseHeaders.set("Content-Type", "video/mp4")
        req.sendResponseHeaders(if (initial) 503 else 200, if (initial) -1 else body.size.toLong())
        if (!initial) req.responseBody.write(body)
        req.close()
    }
    server.start()
    val origin = "http://127.0.0.1:${server.address.port}"
    try {
        suspend fun resolve(path: String): Boolean {
            val url = "$origin/$path"
            val doc = Jsoup.parse("""<video src="$url"></video>""", "$origin/watch")
            return Playback.linksFromPage("Fixture", origin, doc.baseUri(), doc, listOf(Playback.Source(url)), {}, {})
        }
        repeat(2) { attempt ->
            val error = runCatching { resolve("missing.mp4") }.exceptionOrNull()
            check(error?.message.orEmpty().contains("HTTP 404")) { "FAIL playback-missing: missing media must remain missing" }
            check(misses.get() == attempt + 1) { "FAIL playback-missing: confirmed missing media was requested twice in one resolution" }
        }
        check(resolve("retry.mp4") && temporary.get() == 2) { "FAIL playback-missing: temporary failures must remain retryable" }
    } finally {
        server.stop(0)
    }
}

package com.cloudextensions.russian

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

internal fun testTranslationFallback() = runBlocking {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { request ->
        val (status, payload) = when (request.requestURI.path) {
            "/primary" -> 503 to """{"error":"unavailable"}"""
            "/backup" -> 200 to """{"responseStatus":200,"responseData":{"translatedText":"зимний сад"}}"""
            "/wrong-language" -> 200 to """{"responseStatus":200,"responseData":{"translatedText":"garden"}}"""
            else -> 429 to """{"responseStatus":429,"quotaFinished":true,"responseData":{"translatedText":"лимит"}}"""
        }
        val bytes = payload.toByteArray()
        request.sendResponseHeaders(status, bytes.size.toLong())
        request.responseBody.use { it.write(bytes) }
    }
    server.start()
    try {
        val origin = "http://127.0.0.1:${server.address.port}"
        val primary = Translation.Endpoint("$origin/primary", Translation.Format.COMPACT)
        fun backup(path: String) = Translation.Endpoint("$origin/$path", Translation.Format.MY_MEMORY)
        withTimeout(5_000) {
            check(Translation.firstTranslation(listOf(primary, backup("backup")), "winter garden", "ru") == "зимний сад")
            check(Translation.firstTranslation(listOf(primary, backup("wrong-language"), backup("quota")), "winter garden", "ru") == null)
            check(Translation.translated("Medical nurse") == "медицинская сестра")
            check(Translation.translated("Медсёстры") == "nurses")
        }
    } finally {
        server.stop(0)
    }
}

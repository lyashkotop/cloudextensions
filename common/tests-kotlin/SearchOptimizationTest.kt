package com.cloudextensions.russian

import android.content.SharedPreferences
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newMovieSearchResponse
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private inline fun <reified T> stub(crossinline invoke: (String, Array<out Any?>) -> Any?): T =
    T::class.java.cast(Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, method, args ->
        invoke(method.name, args ?: emptyArray())
    })

private fun translationPreferences(): SharedPreferences {
    val store = mutableMapOf<String, Any?>()
    return stub<SharedPreferences> { method, args ->
        when (method) {
            "getString", "getLong" -> store[args[0] as String] ?: args[1]
            "edit" -> {
                val changes = mutableMapOf<String, Any?>()
                lateinit var editor: SharedPreferences.Editor
                editor = stub { action, params ->
                    when (action) {
                        "putLong", "putString" -> editor.also { changes[params[0] as String] = params[1] }
                        "remove" -> editor.also { changes[params[0] as String] = null }
                        "apply" -> changes.forEach { (key, value) ->
                            if (value == null) store.remove(key) else store[key] = value
                        }
                        else -> error("Unexpected editor operation: $action")
                    }
                }
                editor
            }
            else -> error("Unexpected preferences operation: $method")
        }
    }
}

internal fun testSearchOptimizations() = runBlocking {
    withTimeout(5_000) {
        val prefs = translationPreferences()
        val caches = List(8) { TranslationCache() }
        val calls = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        suspend fun fetch(): String {
            calls.incrementAndGet()
            started.complete(Unit)
            release.await()
            return "translated"
        }
        val first = async { caches.first().resolve("shared-success", prefs, ::fetch) }
        started.await()
        val listeners = caches.map { cache -> async { cache.resolve("shared-success", prefs, ::fetch) } }
        first.cancelAndJoin()
        release.complete(Unit)
        check(listeners.awaitAll().all { it == "translated" } && calls.get() == 1) {
            "Concurrent plugin copies must share one translation even if the initiating search is cancelled"
        }
        val misses = AtomicInteger()
        check(caches.map { cache -> async { cache.resolve("shared-null", prefs) { misses.incrementAndGet(); null } } }
            .awaitAll().all { it == null } && misses.get() == 1) {
            "A failing translation backend must not be called again by every waiting plugin"
        }
        val singleCache = TranslationCache()
        val local = AtomicInteger()
        check(List(16) { async { singleCache.resolve("jvm-only", null) { local.incrementAndGet(); "ok" } } }
            .awaitAll().all { it == "ok" } && local.get() == 1)

        val file = File.createTempFile("catalogue-test", ".png")
        try {
            val source = object : MainAPI() { override var mainUrl = "https://performance.example" }
            fun card(id: Int, image: String?) =
                source.newMovieSearchResponse("Example $id", "${source.mainUrl}/$id", TvType.NSFW) { posterUrl = image }
            val poster = file.toURI().toString()
            val catalogue = (1..7).map { card(it, if (it in listOf(2, 4)) null else poster) }
            val repairs = mutableListOf<String>()
            val result = SearchPosters.prepare(catalogue, System.nanoTime() + 2_000_000_000, repair = {
                repairs += it.url
                it.copy(posterUrl = poster)
            })
            check(repairs == listOf(catalogue[1].url))
            check(result.map { it.url } == catalogue.map { it.url })
            check(result.take(3).all { it.posterUrl == poster } && result[3].posterUrl == null)
        } finally {
            file.delete()
        }
    }
}

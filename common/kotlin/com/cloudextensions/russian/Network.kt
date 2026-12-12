package com.cloudextensions.russian

import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.network.CloudflareKiller
import java.io.IOException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document

private const val MAX_RETRY_SECONDS = 3
private const val MILLIS_PER_SECOND = 1000L
private const val MAX_RETRY_MS = 3000L
private const val SMALL_CACHE_SIZE = 8
private const val PAGE_CACHE_SIZE = 24
private const val PAGE_SLOTS = 6
private const val PAGE_TIMEOUT_MS = 18_000L
private const val FRESH_SECONDS = 30L
private const val CACHE_SECONDS = 75L
private const val MILLIS_PER_MINUTE = 60_000
private const val FAILURE_COOLDOWN_SECONDS = 4L
private const val BROWSER_TIMEOUT_MS = 10_000L
private const val DOCUMENT_TIMEOUT_MS = 7000L
private const val CALL_SECONDS = 15L
private const val CONNECT_SECONDS = 8L
private const val READ_SECONDS = 12L

object Network {
    private val cloudflare by lazy { CloudflareKiller() }
    private const val BDSMPORN_HOST = "ru.bdsm-porn.cc"

    private data class BrowserSession(val clearance: String, val userAgent: String)

    @Volatile private var bdsmPornSession: BrowserSession? = null
    private val bdsmPornBrowser = Mutex()
    private var lastRejectedBrowserCheck: Long? = null

    private fun rememberBrowserSession(request: Request) {
        if (!request.url.isHttps || request.url.host != BDSMPORN_HOST) return
        val clearance =
            request.header("Cookie")?.split(';')?.map(String::trim)?.firstOrNull {
                it.startsWith("cf_clearance=") && it.length > "cf_clearance=".length
            } ?: return
        val agent = request.header("User-Agent") ?: return
        bdsmPornSession = BrowserSession(clearance, agent)
    }

    private class HttpFailure(
        val code: Int,
        val url: String,
        val retryAfter: String? = null,
        val browserCheck: Boolean = false,
    ) : IOException("HTTP $code: ${url.toHttpUrlOrNull()?.host}")

    private val challengeHandler = Interceptor { chain ->
        cloudflare.intercept(
            object : Interceptor.Chain by chain {
                override fun proceed(request: Request): Response {
                    val response = chain.proceed(request)
                    // Reverse proxies can replace Server while preserving the explicit challenge
                    // marker.
                    return if (
                        response.code in setOf(HttpStatus.FORBIDDEN, HttpStatus.UNAVAILABLE) &&
                            response.header("cf-mitigated").equals("challenge", true)
                    )
                        response.newBuilder().header("Server", "cloudflare").build()
                    else response
                }
            }
        )
    }

    fun retryDelay(value: String?): Long? {
        if (value.isNullOrBlank()) return 750L
        val seconds = value.trim().toLongOrNull()
        if (seconds != null)
            return if (seconds in 0..MAX_RETRY_SECONDS) seconds * MILLIS_PER_SECOND else null
        val wait =
            try {
                java.text
                    .SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US)
                    .parse(value)!!
                    .time - System.currentTimeMillis()
            } catch (_: Exception) {
                return null
            }
        return wait.coerceAtLeast(0).takeIf { it <= MAX_RETRY_MS }
    }

    private data class PageKey(val request: PageRequest, val referer: String)

    private val cache =
        Collections.synchronizedMap(BoundedMap<PageKey, Pair<Long, Document>>(PAGE_CACHE_SIZE))
    // Rating lookups for off-screen cards must not evict recently reviewed detail pages.
    private val backgroundCache =
        Collections.synchronizedMap(BoundedMap<PageKey, Pair<Long, Document>>(SMALL_CACHE_SIZE))
    private val detailCache =
        Collections.synchronizedMap(BoundedMap<PageKey, Pair<Long, Document>>(PAGE_CACHE_SIZE))

    private class PageGate(val mutex: Mutex = Mutex(), var users: Int = 1)

    private val locks = ConcurrentHashMap<Pair<PageKey, Boolean>, PageGate>()
    private val permits = Semaphore(PAGE_SLOTS)
    private const val detailConcurrency = 4
    private val detailPermits = Semaphore(detailConcurrency)
    // A homepage can request all sections at once. Use a bounded dispatcher for those HTML
    // requests.
    private const val catalogueConcurrency = 12
    private val cataloguePermits = Semaphore(catalogueConcurrency)
    private val catalogueDispatcher =
        okhttp3.Dispatcher().apply {
            maxRequests = catalogueConcurrency
            maxRequestsPerHost = catalogueConcurrency
        }

    private object Catalogue : AbstractCoroutineContextElement(Catalogue.Key) {
        object Key : CoroutineContext.Key<Catalogue>
    }

    // OkHttp otherwise queues a tap behind the same host's listing and rating calls.
    private val detailDispatcher =
        okhttp3.Dispatcher().apply {
            maxRequests = detailConcurrency
            maxRequestsPerHost = detailConcurrency
        }

    internal object OpeningDetail : AbstractCoroutineContextElement(OpeningDetail.Key) {
        object Key : CoroutineContext.Key<OpeningDetail>
    }

    internal object CacheDetail : AbstractCoroutineContextElement(CacheDetail.Key) {
        object Key : CoroutineContext.Key<CacheDetail>
    }

    private val backgroundPermits = Semaphore(2)

    internal object Background : AbstractCoroutineContextElement(Background.Key) {
        object Key : CoroutineContext.Key<Background>
    }

    const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    const val RUSSIAN_LANGUAGE = "ru-RU,ru;q=0.9,en;q=0.8"

    fun headers(referer: String) = mapOf("User-Agent" to USER_AGENT, "Referer" to referer)

    fun imageHeaders(image: String?, referer: String): Map<String, String> {
        val result = headers(referer).toMutableMap()
        try {
            val url = (image ?: referer).toHttpUrlOrNull()
            if (url != null) {
                val cookies = app.baseClient.cookieJar.loadForRequest(url)
                if (cookies.isNotEmpty())
                    result["Cookie"] = cookies.joinToString("; ") { it.name + "=" + it.value }
            }
        } catch (_: Exception) {}
        return result
    }

    fun replacementImageHeaders(
        poster: String,
        url: String,
        headers: Map<String, String>,
    ): Map<String, String> =
        headers.filterKeys { !it.equals("Cookie", ignoreCase = true) } +
            imageHeaders(poster, headers["Referer"] ?: url)

    suspend fun cataloguePage(request: PageRequest, referer: String): Document = catalogue {
        page(request, referer)
    }

    internal suspend fun <T> catalogue(block: suspend () -> T): T =
        withContext(Catalogue) { block() }

    suspend fun page(request: PageRequest, referer: String): Document =
        RequestLimits.required("Страница", PAGE_TIMEOUT_MS) {
            if (coroutineContext[Background.Key] != null) {
                backgroundPermits.withPermit { pageUnbounded(request, referer) }
            } else pageUnbounded(request, referer)
        }

    private suspend fun pageUnbounded(request: PageRequest, referer: String): Document {
        val revalidate =
            request.headers.any { (key, value) ->
                key.equals("Cache-Control", true) &&
                    value.split(',').any { it.trim().equals("no-cache", true) }
            }
        // Successful pages are identical for callers with different 404 handling.
        val effectiveReferer =
            request.headers.entries.lastOrNull { it.key.equals("Referer", true) }?.value ?: referer
        val key = PageKey(request.copy(allowNotFound = false), effectiveReferer)
        val retain = coroutineContext[CacheDetail.Key] != null
        val opening = coroutineContext[OpeningDetail.Key] != null
        val refresh =
            request.url.toHttpUrlOrNull()?.host.orEmpty().endsWith(".strip2.co") &&
                request.data == null
        val targetCache =
            when {
                retain -> detailCache
                coroutineContext[Background.Key] != null -> backgroundCache
                else -> cache
            }
        fun usable(entry: Pair<Long, Document>?, seconds: Long = 30) =
            entry
                ?.takeIf { System.nanoTime() - it.first < TimeUnit.SECONDS.toNanos(seconds) }
                ?.second
                ?.takeIf {
                    request.allowNotFound || it.attr("data-response-code") !in setOf("404", "410")
                }
        fun cached() =
            if (revalidate) null
            else {
                val dedicated =
                    if (retain)
                        usable(detailCache[key], if (refresh) FRESH_SECONDS else CACHE_SECONDS)
                    else null
                val recent =
                    listOfNotNull(cache[key], backgroundCache[key]).firstOrNull {
                        usable(it) != null
                    }
                if (dedicated == null && retain && recent != null) detailCache[key] = recent
                dedicated ?: recent?.second ?: usable(detailCache[key])
            }
        cached()?.let {
            return it
        }
        val requestPermits =
            when {
                opening -> detailPermits
                coroutineContext[Catalogue.Key] != null -> cataloguePermits
                else -> permits
            }
        // A tap uses its reserved dispatcher even if speculative work is already queued for this
        // URL.
        val lockKey = key to (retain && opening)
        val gate =
            locks.compute(lockKey) { _, pending -> pending?.also { it.users++ } ?: PageGate() }!!
        return try {
            gate.mutex.withLock {
                cached()
                    ?: requestPermits.withPermit {
                        // Strip2 can serve cached documents with expired signed thumbnails/media
                        // URLs.
                        val fetchUrl =
                            if (refresh)
                                request.url +
                                    (if (request.url.contains('?')) "&" else "?") +
                                    "_refresh=" +
                                    (System.currentTimeMillis() / MILLIS_PER_MINUTE)
                            else request.url
                        val builder = Request.Builder().url(fetchUrl)
                        for ((k, v) in headers(referer) + request.headers) builder.header(k, v)
                        request.data?.let { values ->
                            val form = FormBody.Builder()
                            values.forEach { (k, v) -> form.add(k, v) }
                            builder.post(form.build())
                        }
                        val initial = builder.build()
                        val sessionAtRequest = bdsmPornSession
                        val document =
                            try {
                                try {
                                    execute(initial, request.allowNotFound)
                                } catch (failure: HttpFailure) {
                                    if (failure.code != HttpStatus.TOO_MANY_REQUESTS) throw failure
                                    val delay = retryDelay(failure.retryAfter) ?: throw failure
                                    kotlinx.coroutines.delay(delay)
                                    // A redirect can terminate on another host; retry the failing
                                    // endpoint once.
                                    val retry =
                                        initial
                                            .newBuilder()
                                            .url(failure.url)
                                            .apply {
                                                if (failure.url != fetchUrl) get()
                                                if (
                                                    failure.url.toHttpUrlOrNull()?.host !=
                                                        initial.url.host
                                                ) {
                                                    removeHeader("Cookie")
                                                    removeHeader("Authorization")
                                                }
                                            }
                                            .build()
                                    execute(retry, request.allowNotFound)
                                }
                            } catch (failure: HttpFailure) {
                                if (
                                    failure.code !in
                                        setOf(HttpStatus.FORBIDDEN, HttpStatus.UNAVAILABLE)
                                )
                                    throw failure
                                if (
                                    initial.url.host == BDSMPORN_HOST &&
                                        failure.url.toHttpUrlOrNull()?.host == BDSMPORN_HOST
                                ) {
                                    if (!failure.browserCheck) throw failure
                                    bdsmPornBrowser.withLock browser@{
                                        // Concurrent query variants can reuse the session acquired
                                        // by the first request.
                                        if (
                                            bdsmPornSession != null &&
                                                bdsmPornSession != sessionAtRequest
                                        ) {
                                            try {
                                                return@browser execute(
                                                    initial,
                                                    request.allowNotFound,
                                                )
                                            } catch (retry: HttpFailure) {
                                                if (!retry.browserCheck) throw retry
                                            }
                                        }
                                        val now = System.nanoTime()
                                        val lastFailure = lastRejectedBrowserCheck
                                        if (
                                            lastFailure != null &&
                                                now - lastFailure <
                                                    TimeUnit.SECONDS.toNanos(
                                                        FAILURE_COOLDOWN_SECONDS
                                                    )
                                        ) {
                                            throw bdsmPornAccessError()
                                        }
                                        val checked =
                                            withTimeoutOrNull(BROWSER_TIMEOUT_MS) {
                                                try {
                                                    browserDocument(
                                                        request,
                                                        referer,
                                                        initial,
                                                        failure,
                                                        fetchUrl,
                                                    )
                                                } catch (retry: HttpFailure) {
                                                    if (
                                                        retry.code !in
                                                            setOf(
                                                                HttpStatus.FORBIDDEN,
                                                                HttpStatus.UNAVAILABLE,
                                                            )
                                                    )
                                                        throw retry
                                                    null
                                                }
                                            }
                                        if (checked == null) {
                                            lastRejectedBrowserCheck = System.nanoTime()
                                            throw bdsmPornAccessError()
                                        }
                                        lastRejectedBrowserCheck = null
                                        checked
                                    }
                                } else
                                    kotlinx.coroutines.withTimeout(DOCUMENT_TIMEOUT_MS) {
                                        browserDocument(
                                            request,
                                            referer,
                                            initial,
                                            failure,
                                            fetchUrl,
                                        )
                                    }
                            }
                        if (refresh) document.setBaseUri(request.url)
                        Metadata.alias(request.url, document.baseUri())
                        if (!revalidate) targetCache[key] = System.nanoTime() to document
                        document
                    }
            }
        } finally {
            locks.computeIfPresent(lockKey) { _, pending ->
                if (--pending.users == 0) null else pending
            }
        }
    }

    internal fun accessDenied(error: Exception): Boolean =
        (error as? HttpFailure)?.code == HttpStatus.FORBIDDEN ||
            (error is ErrorLoadingException && error.message == bdsmPornAccessError().message)

    private fun bdsmPornAccessError() =
        ErrorLoadingException("BDSM-Porn.cc: Cloudflare не подтвердил сеанс CloudStream (HTTP 403)")

    private suspend fun browserDocument(
        request: PageRequest,
        referer: String,
        initial: Request,
        failure: HttpFailure,
        fetchUrl: String,
    ): Document {
        val sameHost = failure.url.toHttpUrlOrNull()?.host == initial.url.host
        val extra =
            headers(referer) +
                request.headers.filterKeys {
                    sameHost || it.lowercase() !in setOf("cookie", "authorization")
                }
        val response =
            if (request.data == null || failure.url != fetchUrl) {
                app.get(failure.url, headers = extra, interceptor = challengeHandler)
            } else
                app.post(
                    failure.url,
                    headers = extra,
                    data = request.data,
                    interceptor = challengeHandler,
                )
        try {
            if (
                response.code !in HttpStatus.OK..HttpStatus.SUCCESS_END &&
                    !(request.allowNotFound &&
                        response.code in setOf(HttpStatus.NOT_FOUND, HttpStatus.GONE))
            ) {
                throw HttpFailure(response.code, response.url)
            }
            if (response.code in HttpStatus.OK..HttpStatus.SUCCESS_END)
                rememberBrowserSession(response.okhttpResponse.request)
            return Jsoup.parse(response.text, response.url).apply {
                attr("data-response-code", response.code.toString())
            }
        } finally {
            response.okhttpResponse.close()
        }
    }

    private class PageClients(val base: OkHttpClient) {
        private fun client(dispatcher: okhttp3.Dispatcher): OkHttpClient =
            base
                .newBuilder()
                .dispatcher(dispatcher)
                .callTimeout(CALL_SECONDS, TimeUnit.SECONDS)
                .connectTimeout(CONNECT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(READ_SECONDS, TimeUnit.SECONDS)
                .build()

        val listing = client(base.dispatcher)
        val detail by lazy { client(detailDispatcher) }
        val catalogue by lazy { client(catalogueDispatcher) }
    }

    @Volatile private var pageClients: PageClients? = null

    private fun pageClients(base: OkHttpClient): PageClients =
        pageClients?.takeIf { it.base === base }
            ?: synchronized(this) {
                pageClients?.takeIf { it.base === base }
                    ?: PageClients(base).also { pageClients = it }
            }

    private suspend fun execute(request: Request, allowNotFound: Boolean): Document {
        val clients = pageClients(app.baseClient)
        val standard =
            when {
                coroutineContext[OpeningDetail.Key] != null -> clients.detail
                coroutineContext[Catalogue.Key] != null -> clients.catalogue
                else -> clients.listing
            }
        val client =
            if (request.url.host != BDSMPORN_HOST || bdsmPornSession == null) standard
            else
                standard
                    .newBuilder()
                    .apply {
                        addNetworkInterceptor { chain ->
                            val outgoing = chain.request()
                            val session = bdsmPornSession
                            if (
                                session == null ||
                                    !outgoing.url.isHttps ||
                                    outgoing.url.host != BDSMPORN_HOST
                            ) {
                                chain.proceed(outgoing)
                            } else {
                                val cookies =
                                    outgoing
                                        .header("Cookie")
                                        .orEmpty()
                                        .split(';')
                                        .map(String::trim)
                                        .filter {
                                            it.isNotEmpty() && !it.startsWith("cf_clearance=")
                                        }
                                val localized =
                                    outgoing
                                        .newBuilder()
                                        .header(
                                            "Cookie",
                                            (cookies + session.clearance).joinToString("; "),
                                        )
                                        .header("User-Agent", session.userAgent)
                                        .build()
                                chain.proceed(localized)
                            }
                        }
                    }
                    .build()
        return read(request, client) { response ->
            if (
                !response.isSuccessful &&
                    !(allowNotFound &&
                        response.code in setOf(HttpStatus.NOT_FOUND, HttpStatus.GONE))
            ) {
                throw HttpFailure(
                    response.code,
                    response.request.url.toString(),
                    response.header("Retry-After"),
                    browserCheck =
                        response.header("cf-mitigated").equals("challenge", ignoreCase = true),
                )
            }
            val text =
                response.body?.string()
                    ?: throw ErrorLoadingException("Пустой ответ: ${request.url.host}")
            val envelope =
                if (text.trimStart().startsWith("{")) {
                    try {
                        org.json.JSONObject(text)
                    } catch (_: org.json.JSONException) {
                        null
                    }
                } else null
            val page =
                Jsoup.parse(
                    envelope?.optString("html")?.takeIf(String::isNotBlank) ?: text,
                    response.request.url.toString(),
                )
            if (envelope?.has("results_remaining") == true) {
                page.attr("data-results-remaining", envelope.optInt("results_remaining").toString())
            }
            page.attr("data-response-code", response.code.toString())
            page
        }
    }

    suspend fun <T> read(request: Request, client: OkHttpClient, parse: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            response.use {
                                if (continuation.isActive) continuation.resume(parse(it))
                            }
                        } catch (error: Exception) {
                            if (continuation.isActive) continuation.resumeWithException(error)
                        }
                    }
                }
            )
        }
}

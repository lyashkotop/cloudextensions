package com.example.ebalka

import com.cloudextensions.russian.*
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.MovieSearchResponse
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document

private const val DEFAULT_RUSSIAN_HOST = "ebalko.1bigboss.top"
private const val HOME_SNAPSHOT_MAX_AGE_MS = 7 * 86_400_000L
private const val LATEST_PATH = "/latest-videos/"
private const val LATEST_BLOCK = "#list_videos_most_recent_videos_items, #list_videos_latest_videos_items"
private const val CATALOGUE_SEARCH_PAGES = 10

class EbalkaProvider: RussianProvider(SiteSpec(
    id="Ebalka", title="Ebalka", origin="https://$DEFAULT_RUSSIAN_HOST",
    cards=".card_video", link="a[href]", titleSelector=".card__title", searchMode="get",
    searchContainer="#list_videos_videos_list_search_result",
    tagSelector=".video__tags-container a", descriptionSelector=".video__description", related="#list_videos_related_videos",
    detailTitleSelector="h1.video__title", titleLanguage="ru",
    sections=listOf(
        Section("Новинки", LATEST_PATH),
        Section("Блюет","/tags/blyuet/"),
        Section("Инцест","/tags/incest/"),
        Section("Лишение девственности","/tags/lishenie-devstvennosti/"),
        Section("Целки","/tags/devstvennica/"),
        Section("Кастинги Пьера Вудмана","/tags/kastingi-pera-vudmana/"),
        Section("В школе","/tags/v-shkole/"),
        Section("Секс со спящими","/tags/seks-so-spyashchimi/"),
        Section("Училки","/tags/uchilki/"),
        Section("Вечеринки курских студентов","/tags/vecherinki-kurskih-studentov/"),
        Section("Женская измена","/tags/jenskaya-izmena/"),
        Section("Двойное проникновение","/tags/dvoynoe-proniknovenie/"),
        Section("Секс путешествие в Египте","/tags/seks-puteshestvie-v-egipte/"),
        Section("Свингеры","/tags/svingery/"),
        Section("Зрелые лесби с молодыми","/tags/zrelye-lesbi-s-molodymi/"),
        Section("Кап Даг","/tags/kap-dag/"),
        Section("В бане и сауне","/tags/v-bane-i-saune/"),
        Section("Зрелая с молодым","/tags/zrelaya-s-molodym/"),
        Section("Ганг - банг","/tags/gang-bang/"),
        Section("Секс за деньги","/tags/seks-za-dengi/"),
        Section("Гинекологическое зеркало","/tags/vaginalnyy-rasshiritel/"),
        Section("Секс под наркозом","/tags/seks-pod-narkozom/"),
        Section("В свадебном платье","/tags/v-svadebnom-plate/"),
        Section("Порно с китаянками","/tags/porno-s-kitayankami/"),
        Section("Босс и секретарша","/tags/sekretarsha/"),
        Section("Двойной фистинг","/tags/dvoynoy-fisting/"),
        Section("Скрытая камера в сауне","/tags/skrytaya-kamera-v-saune/"),
        Section("Подборка нарезок видео","/tags/podborka-narezka-video/"),
        Section("Ректальный градусник","/tags/rektalnyy-gradusnik/"),
        Section("МЖМ","/tags/dvoe-na-odnu/"),
        Section("Жена и муж","/tags/jena-i-muj/"),
    )
)) {
    private val englishHost = "www.fuckingbear.com"
    private val russianHost = Regex("""(?:ebalko\.1bigboss\.top|(?:[0-9]*ebalka|ebalka[0-9]+)\.ru\.actor)""")
    private val mirrors = listOf(DEFAULT_RUSSIAN_HOST, "29ebalka.ru.actor", "39ebalka.ru.actor", "1ebalka.ru.actor", "ebalka1.ru.actor")
    @Volatile private var catalogueHost: String? = null
    private val russianText = Regex("[А-Яа-яЁё]")

    override suspend fun searchRequest(term: String): PageRequest {
        val base = mainUrl.toHttpUrlOrNull() ?: return super.searchRequest(term)
        val url = base.newBuilder().encodedPath("/search/").query(null).addQueryParameter("q", term)
        if (russianHost.matches(base.host) && !russianText.containsMatchIn(term) && term.any { it in 'A'..'Z' || it in 'a'..'z' }) {
            url.host(englishHost)
        }
        return PageRequest(url.build().toString())
    }

    override suspend fun page(request: PageRequest): Document {
        val url = request.url.toHttpUrlOrNull() ?: return super.page(request)
        if (url.encodedPath.trimEnd('/') == "/search" &&
            url.queryParameter("q") != null && (russianHost.matches(url.host) || url.host == englishHost)) {
            return searchPage(request, url)
        }
        val target = russianVideoUrl(url) ?: url
        if (russianHost.matches(target.host) && videoId(target) != null) return videoPage(request, target)
        if (russianHost.matches(target.host)) {
            if (spec.sections.any { target.encodedPath.startsWith(it.path) }) return cataloguePage(request, target)
            return russianPage(request, target)
        }
        return super.page(request)
    }

    private fun hasSearchCards(document: Document): Boolean =
        document.selectFirst(spec.searchContainer)?.selectFirst(spec.cards) != null

    private fun isSearchReply(document: Document, request: PageRequest): Boolean =
        isSearchResult(document, request) && document.attr("data-response-code") !in setOf("404", "410") &&
            (hasSearchCards(document) || Metadata.emptySearch(document, request))

    private suspend fun searchPage(request: PageRequest, url: HttpUrl): Document = coroutineScope {
        val host = catalogueHost ?: mainUrl.toHttpUrlOrNull()?.host?.takeIf(russianHost::matches) ?: DEFAULT_RUSSIAN_HOST
        val russian = async {
            RequestLimits.optional(3_400) { russianPage(request, url.newBuilder().host(host).build()) }
        }
        val english = async {
            RequestLimits.optional(3_400) {
                val alternate = request.copy(
                    url = url.newBuilder().host(englishHost).build().toString(),
                    headers = request.headers + ("Accept-Language" to "en-US,en;q=0.9"),
                )
                Network.cataloguePage(alternate, "https://$englishHost/").takeIf { isSearchReply(it, alternate) }
            }
        }
        val catalogue = async {
            delay(1_200)
            searchPublicCatalogue(request, url, host)
        }
        val preferred = if (url.host == englishHost) english else russian
        val fallback = if (url.host == englishHost) russian else english
        val first = preferred.await()
        if (first != null && hasSearchCards(first)) {
            fallback.cancel()
            catalogue.cancel()
            return@coroutineScope first
        }
        val second = fallback.await()
        val reply = second?.takeIf(::hasSearchCards) ?: first ?: second
        if (reply != null) {
            catalogue.cancel()
            return@coroutineScope reply
        }
        catalogue.await() ?: throw ErrorLoadingException("Ebalka: зеркала не вернули страницу поиска.")
    }

    private val word = Regex("""[\p{L}\p{N}]+""")
    private val ending = Regex("""(?:ая|ую|ые|ой|ых|ым|ого|ами|ями|ах|ям|ам|а|ы|у|е|и)$""")

    private fun terms(text: String): Set<String> =
        word.findAll(text.lowercase().replace('ё', 'е')).map { match ->
            val token = match.value
            val stem = token.replace(ending, "")
            if (stem.length >= 4) stem else token
        }.toSet()

    private suspend fun catalogueDocument(url: HttpUrl): Document? = RequestLimits.optional(3_000) {
        val request = PageRequest(url.toString(), headers = mapOf("Accept-Language" to Network.RUSSIAN_LANGUAGE))
        Network.cataloguePage(request, "https://${url.host}/").takeIf {
            it.baseUri().toHttpUrlOrNull() == url
        }
    }

    private suspend fun searchPublicCatalogue(request: PageRequest, url: HttpUrl, host: String): Document? {
        if (url.queryParameterNames != setOf("q") || request.data != null) return null
        val query = terms(url.queryParameter("q") ?: return null)
        if (query.isEmpty()) return null
        val root = url.newBuilder().host(host).encodedPath("/").query(null).build()
        val pages = coroutineScope {
            val tags = async { catalogueDocument(root.newBuilder().encodedPath("/tags/").build()) }
            val latest = async { catalogueDocument(root.newBuilder().encodedPath(LATEST_PATH).build()) }
            val directory = tags.await()
            val topics = directory?.select("a.tag_list[href], a.card__wrap[href^=/categories/]").orEmpty()
                .filter { link ->
                    val label = link.attr("title").ifBlank { link.ownText() }
                    terms(label).containsAll(query)
                }.mapNotNull { link ->
                    root.resolve(link.attr("href"))?.takeIf { address ->
                        address.host == host && address.isHttps && address.query == null &&
                            address.pathSegments.first() in setOf("tags", "categories")
                    }
                }.distinct().take(3)
            val first = latest.await()
            val next = first?.select("a.pagination__item[href]").orEmpty().mapNotNull { link ->
                root.resolve(link.attr("href"))?.takeIf { address ->
                    address.host == host && address.isHttps && address.query == null &&
                        address.pathSegments.first() == "latest-videos" &&
                        (address.pathSegments.getOrNull(1)?.toIntOrNull() ?: 0) in 2..CATALOGUE_SEARCH_PAGES
                }
            }.distinct()
            val otherListings = listOf("/most-popular/", "/top-rated/", "/tags/podborka-narezka-video/")
            val routes = (topics + next + otherListings.mapNotNull { root.resolve(it) }).distinct()
            listOfNotNull(first) + routes.map { async { catalogueDocument(it) } }.awaitAll().filterNotNull()
        }
        // Keep only matching video titles. A partial catalogue has no search pagination.
        val result = Document.createShell(url.newBuilder().host(host).build().toString())
        val grid = result.body().appendElement("div").attr("id", spec.searchContainer.removePrefix("#"))
        val seen = mutableSetOf<String>()
        var hasListing = false
        for (page in pages) {
            for (card in page.select(spec.cards)) {
                val link = card.selectFirst(spec.link)?.absUrl("href")?.toHttpUrlOrNull() ?: continue
                val id = videoId(link) ?: continue
                if (link.host != host) continue
                hasListing = true
                val title = card.selectFirst(spec.titleSelector)?.text() ?: continue
                if (!terms(title).containsAll(query) || !seen.add(id)) continue
                grid.appendChild(card.clone())
            }
        }
        return result.takeIf { hasListing }
    }

    private suspend fun cataloguePage(request: PageRequest, target: HttpUrl): Document = coroutineScope {
        val russian = async { RequestLimits.optional(4_200) { russianPage(request, target, requireCards = true) } }
        val frontPage = if (target.encodedPath == LATEST_PATH && target.query == null) {
            async {
                delay(700)
                latestFromFrontPage(request, target)
            }
        } else null
        val fallback = async {
            delay(1_300)
            val english = target.newBuilder().host(englishHost).build()
            RequestLimits.optional(2_800) {
                val document = Network.cataloguePage(request.copy(url = english.toString()), "https://$englishHost/")
                val actual = document.baseUri().toHttpUrlOrNull()
                document.takeIf {
                    actual?.host == englishHost && actual.encodedPath.trimEnd('/') == target.encodedPath.trimEnd('/') &&
                        document.selectFirst(spec.cards) != null
                }
            }
        }
        val first = russian.await()
        if (first?.selectFirst(spec.cards) != null) {
            fallback.cancel()
            frontPage?.cancel()
            return@coroutineScope first
        }
        val alternate = fallback.await() ?: first
        if (alternate != null) {
            frontPage?.cancel()
            return@coroutineScope alternate
        }
        frontPage?.await() ?: throw ErrorLoadingException("Ebalka: раздел временно недоступен на зеркалах.")
    }

    private suspend fun latestFromFrontPage(request: PageRequest, target: HttpUrl): Document? = coroutineScope {
        val root = target.newBuilder().encodedPath("/").build()
        val russian = async {
            RequestLimits.optional(1_150) {
                russianPage(request.copy(url = root.toString()), root, requireLatest = true)
            }?.let(::latestBlock)
        }
        val english = async {
            val address = root.newBuilder().host(englishHost).build()
            RequestLimits.optional(1_150) {
                Network.cataloguePage(request.copy(url = address.toString()), address.toString())
                    .takeIf { it.baseUri().toHttpUrlOrNull()?.let { url -> url.host == englishHost && url.encodedPath == "/" } == true }
            }?.let(::latestBlock)
        }
        russian.await()?.also { english.cancel() } ?: english.await()
    }

    private fun latestBlock(document: Document): Document? {
        val block = document.selectFirst(LATEST_BLOCK)
            ?.takeIf { it.selectFirst(spec.cards) != null } ?: return null
        return Document.createShell(document.baseUri()).also { it.body().appendChild(block.clone()) }
    }

    private suspend fun videoPage(request: PageRequest, target: HttpUrl): Document = coroutineScope {
        val id = checkNotNull(videoId(target))
        val english = target.newBuilder().host(englishHost).setPathSegment(0, "video").query(null).build()
        val russian = async { RequestLimits.optional(7_800) { russianPage(request, target) } }
        val fallback = async {
            delay(450)
            RequestLimits.optional(2_900) {
                val document = Network.page(request.copy(url = english.toString()), "https://$englishHost/")
                val actual = document.baseUri().toHttpUrlOrNull()
                document.takeIf {
                    actual?.host == englishHost && actual.pathSegments.firstOrNull() == "video" &&
                        actual.pathSegments.getOrNull(1) == id && it.selectFirst("h1.video__title") != null
                }
            }
        }
        val first = select<Document?> {
            russian.onAwait { it }
            fallback.onAwait { it }
        }
        if (first != null && first.attr("data-response-code") !in setOf("404", "410")) {
            russian.cancel()
            fallback.cancel()
            return@coroutineScope first
        }
        fallback.await() ?: russian.await()
            ?: throw ErrorLoadingException("Ebalka: ни один адрес не открыл этот ролик.")
    }

    private suspend fun requestMirror(request: PageRequest, url: HttpUrl, host: String): Document? {
        val address = url.newBuilder().host(host).build()
        val localized = request.copy(
            url = address.toString(),
            headers = request.headers + ("Accept-Language" to Network.RUSSIAN_LANGUAGE),
        )
        val timeout = when {
            host != DEFAULT_RUSSIAN_HOST -> 2_800L
            videoId(url) != null -> 7_500L
            else -> 4_000L
        }
        return RequestLimits.optional(timeout) { Network.page(localized, "https://$host/") }
    }

    private fun isRequestedVideo(document: Document, id: String): Boolean {
        val actual = document.baseUri().toHttpUrlOrNull() ?: return false
        return russianHost.matches(actual.host) && videoId(actual) == id &&
            document.selectFirst("h1.video__title") != null
    }

    override fun isSearchResult(document: Document, route: PageRequest): Boolean {
        val requested = route.url.toHttpUrlOrNull() ?: return false
        val actual = document.baseUri().toHttpUrlOrNull() ?: return false
        val term = requested.queryParameter("q") ?: return true
        return (russianHost.matches(actual.host) || actual.host == englishHost) &&
            actual.encodedPath.trimEnd('/') == "/search" && actual.queryParameter("q") == term
    }

    private suspend fun russianPage(
        request: PageRequest, url: HttpUrl, requireCards: Boolean = false, requireLatest: Boolean = false,
    ): Document = coroutineScope {
        val path = url.encodedPath.trimEnd('/')
        val video = videoId(url)
        val preferred = if (video != null) listOfNotNull(url.host, catalogueHost)
            else listOfNotNull(catalogueHost, url.host)
        val hosts = (preferred + mirrors).distinct()
        val replies = Channel<Document?>(hosts.size)
        val requests = hosts.mapIndexed { index, host ->
            launch {
                if (index > 0) {
                    val headStart = if (video != null && host != DEFAULT_RUSSIAN_HOST) 300L else 0L
                    val catalogueHeadStart = if (requireCards || requireLatest) 1_600L else 0L
                    delay(index * 125L + headStart + catalogueHeadStart)
                }
                replies.send(requestMirror(request, url, host))
            }
        }
        try {
            var missing: Document? = null
            var emptySearch: Document? = null
            val search = path == "/search" && url.queryParameter("q") != null
            repeat(hosts.size) {
                val document = replies.receive() ?: return@repeat
                val actual = document.baseUri().toHttpUrlOrNull() ?: return@repeat
                if (!russianHost.matches(actual.host)) return@repeat
                if (document.attr("data-response-code") in setOf("404", "410")) {
                    if (request.allowNotFound && actual.encodedPath.trimEnd('/') == path) missing = document
                    return@repeat
                }
                if (video != null) {
                    if (!isRequestedVideo(document, video)) return@repeat
                } else {
                    if (actual.encodedPath.trimEnd('/') != path ||
                        actual.queryParameter("q") != url.queryParameter("q")) return@repeat
                    val language = document.selectFirst("html")?.attr("lang").orEmpty().substringBefore('-')
                    if (!language.equals("ru", ignoreCase = true)) return@repeat
                    if (requireCards && document.selectFirst(spec.cards) == null) return@repeat
                    if (requireLatest && document.selectFirst(LATEST_BLOCK)?.selectFirst(spec.cards) == null) return@repeat
                    if (search) {
                        if (!isSearchReply(document, request)) return@repeat
                        if (!hasSearchCards(document)) {
                            emptySearch = document
                            return@repeat
                        }
                    }
                    catalogueHost = actual.host
                }
                return@coroutineScope document
            }
            emptySearch ?: missing?.takeUnless { search } ?: throw ErrorLoadingException("Ebalka: русские зеркала сейчас не ответили на запрос.")
        } finally {
            requests.forEach { it.cancel() }
        }
    }

    private fun videoId(url: HttpUrl): String? =
        url.pathSegments.getOrNull(1)?.takeIf {
            url.pathSegments.firstOrNull() == "videos" && it.isNotEmpty() && it.all(Char::isDigit)
        }

    private fun russianVideoUrl(url: HttpUrl): HttpUrl? {
        val segments = url.pathSegments
        if (url.host != englishHost || segments.firstOrNull() != "video" || segments.getOrNull(1)?.toIntOrNull() == null) return null
        val base = mainUrl.toHttpUrlOrNull()?.takeIf { russianHost.matches(it.host) } ?: return null
        return url.newBuilder().host(base.host).setPathSegment(0, "videos").query(null).build()
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val result = super.search(query, page)
        return newSearchResponseList(localizeListing(result.items), result.hasNext)
    }

    private val coverSlots = Semaphore(20)
    private val coverClient by lazy {
        com.lagradost.cloudstream3.app.baseClient.newBuilder().dispatcher(okhttp3.Dispatcher().apply {
            maxRequestsPerHost = 20
        }).build()
    }

    private suspend fun homeCover(card: SearchResponse): SearchResponse? {
        val image = card.posterUrl ?: return null
        if (card !is MovieSearchResponse) return null
        val id = card.url.toHttpUrlOrNull()?.let(::videoId) ?: return card
        val folder = ImagePrefetch.cacheDirectory()?.let { File(it, "ebalka-covers") }
        val file = folder?.let { File(it, "$id.jpg") }
        if (file != null && file.isFile && file.length() > 512) {
            return card.copy(posterUrl = file.toURI().toString(), posterHeaders = emptyMap())
        }
        val headers = card.posterHeaders.orEmpty()
        if (PosterRequests.confirmed(image, headers)) return card
        val request = okhttp3.Request.Builder().url(image)
        headers.forEach { (key, value) -> request.header(key, value) }
        val bytes = Network.read(request.build(), coverClient) { response ->
            val body = response.body ?: return@read null
            if (!response.isSuccessful || body.contentLength() > 512_000) return@read null
            val source = body.source()
            if (source.request(512_001)) return@read null
            val data = source.readByteArray()
            if (data.size <= 512) return@read null
            val jpeg = data[0] == 0xff.toByte() && data[1] == 0xd8.toByte()
            val webp = String(data, 8, 4, Charsets.US_ASCII) == "WEBP"
            data.takeIf { jpeg || webp }
        } ?: return null
        PosterRequests.decoded(image, headers)
        if (file == null) return card
        return withContext(Dispatchers.IO) {
            try {
                folder.mkdirs()
                val temp = File.createTempFile("cover-", ".tmp", folder)
                try {
                    temp.writeBytes(bytes)
                    if (temp.renameTo(file)) card.copy(posterUrl = file.toURI().toString(), posterHeaders = emptyMap())
                    else card
                } finally {
                    temp.delete()
                }
            } catch (_: IOException) { card }
        }
    }

    private suspend fun withHomeCovers(cards: List<SearchResponse>, deadline: Long): List<SearchResponse> {
        val accepted = java.util.concurrent.ConcurrentHashMap<String, SearchResponse>()
        RequestLimits.optional(((deadline - System.nanoTime()) / 1_000_000).coerceAtLeast(1)) {
            coroutineScope {
                val rowSlots = Semaphore(5)
                cards.map { card ->
                    async {
                        rowSlots.withPermit {
                            coverSlots.withPermit {
                                RequestLimits.optional(1_500) { homeCover(card) }?.let { accepted[card.url] = it }
                            }
                        }
                    }
                }.awaitAll()
            }
        }
        return cards.mapNotNull { accepted[it.url] }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val started = System.nanoTime()
        if (page == 1 && request.data == LATEST_PATH) withContext(Dispatchers.IO) {
            ImagePrefetch.cacheDirectory()?.let { File(it, "ebalka-covers") }?.listFiles()
                ?.filter { it.extension == "jpg" }?.sortedByDescending { it.lastModified() }
                ?.forEachIndexed { index, file ->
                    if (index >= 500 || System.currentTimeMillis() - file.lastModified() > HOME_SNAPSHOT_MAX_AGE_MS) file.delete()
                }
        }
        val result = RequestLimits.optional(5_200) { super.getMainPage(page, request) }
        val deadline = minOf(started + 5_600_000_000L, System.nanoTime() + 2_800_000_000L)
        val rows = result?.items.orEmpty().mapNotNull { row ->
            val visible = withHomeCovers(row.list, deadline)
            if (visible.isEmpty()) null else row.copy(list = localizeListing(visible))
        }
        if (page == 1 && spec.sections.any { it.path == request.data }) {
            val file = ImagePrefetch.cacheDirectory()?.let { File(it, "ebalka-home/${request.data.hashCode()}.json") }
            if (file != null) {
                if (rows.isEmpty()) return readHomeSnapshot(file, request, deadline)
                saveHomeSnapshot(file, request.data, result?.items.orEmpty().flatMap { it.list })
            }
        }
        return newHomePageResponse(rows, result?.hasNext == true && rows.isNotEmpty())
    }

    private suspend fun readHomeSnapshot(file: File, request: MainPageRequest, deadline: Long): HomePageResponse = withContext(Dispatchers.IO) {
        val empty = newHomePageResponse(emptyList(), false)
        if (!file.isFile || file.length() !in 1..262_144 ||
            System.currentTimeMillis() - file.lastModified() !in 0..HOME_SNAPSHOT_MAX_AGE_MS) {
            return@withContext empty
        }
        val data = try { JSONObject(file.readText()) } catch (_: IOException) { return@withContext empty }
        catch (_: org.json.JSONException) { return@withContext empty }
        val cards = data.optJSONArray("cards")?.takeIf { data.optString("route") == request.data }
            ?: return@withContext empty
        val visible = (0 until cards.length()).mapNotNull { index ->
            val card = cards.optJSONObject(index) ?: return@mapNotNull null
            val url = card.optString("url")
            val address = url.toHttpUrlOrNull() ?: return@mapNotNull null
            if (!(russianHost.matches(address.host) && videoId(address) != null ||
                    address.host == englishHost && address.pathSegments.firstOrNull() == "video")) return@mapNotNull null
            val name = card.optString("title")
            val tags = card.optJSONArray("tags") ?: JSONArray()
            if (name.isBlank() || !ContentPolicy.accepts(name, (0 until tags.length()).map(tags::optString), source = spec.id)) {
                return@mapNotNull null
            }
            newMovieSearchResponse(name, url, TvType.NSFW) {
                posterUrl = Metadata.imageUrl(url, card.optString("poster"))
                posterHeaders = Network.imageHeaders(posterUrl, url)
            }
        }
        val checked = withHomeCovers(visible, deadline)
        if (checked.isEmpty()) empty else newHomePageResponse(request.name, checked, false)
    }

    private suspend fun saveHomeSnapshot(file: File, route: String, cards: List<SearchResponse>) = withContext(Dispatchers.IO) {
        val entries = cards.take(24).map { card ->
            JSONObject().put("title", card.name).put("url", card.url).put("poster", card.posterUrl)
                .put("tags", JSONArray(listingTags(card.url)))
        }
        try {
            val folder = checkNotNull(file.parentFile)
            folder.mkdirs()
            val temporary = File.createTempFile("row-", ".tmp", folder)
            try {
                temporary.writeText(JSONObject().put("route", route).put("cards", JSONArray(entries)).toString())
                temporary.renameTo(file)
            } finally {
                temporary.delete()
            }
        } catch (_: IOException) { /* The live row is already available. */ }
    }

    private suspend fun localizeListing(cards: List<SearchResponse>): List<SearchResponse> {
        val foreign = cards.filterIsInstance<MovieSearchResponse>().filterNot { russianText.containsMatchIn(it.name) }
        if (foreign.isEmpty()) return cards
        val batch = foreign.joinToString(" | ") { it.name.replace('|', '–') }
        val translated = RequestLimits.optional(900) { Translation.text(batch, "ru") }
            ?.split('|')?.map(String::trim)?.takeIf { it.size == foreign.size } ?: return cards
        val titles = foreign.map { it.url }.zip(translated).toMap()
        return cards.map { card ->
            val title = titles[card.url]?.takeIf(russianText::containsMatchIn)
            if (card is MovieSearchResponse && title != null) card.copy(name = title) else card
        }
    }

    override fun readMetadata(document: Document): VideoDetail {
        val detail = super.readMetadata(document)
        if (detail.description.isNotBlank()) return detail
        val description = document.selectFirst("meta[property=og:description]")?.attr("content")
        return detail.copy(description = Metadata.description(description, detail.title))
    }

    override suspend fun enrichMetadata(document: Document, detail: VideoDetail): VideoDetail {
        // Check the site's labels before translation, since translated labels can differ from filter keywords.
        if (!ContentPolicy.accepts(detail.title, detail.tags, detail.description, spec.id)) {
            throw ErrorLoadingException("Видео скрыто фильтром категорий")
        }
        val nativeTags = detail.tags.filter(russianText::containsMatchIn)
        val foreignTags = detail.tags.filterNot(russianText::containsMatchIn)
        return coroutineScope {
            val title = async { russianMetadata(detail.title) }
            val description = async { russianMetadata(detail.description) }
            val tags = async {
                // Translate the published tags together so opening a card doesn't send one request per tag.
                russianMetadata(foreignTags.joinToString(" | "))
                    ?.split('|')?.mapNotNull(Metadata::tag)?.filter(russianText::containsMatchIn).orEmpty()
            }
            detail.copy(
                title = title.await() ?: detail.title,
                description = description.await() ?: detail.description,
                tags = (nativeTags + tags.await().ifEmpty { foreignTags }).distinct(),
            )
        }
    }

    private suspend fun russianMetadata(text: String): String? = when {
        text.isBlank() -> null
        russianText.containsMatchIn(text) -> text
        else -> RequestLimits.optional(1250) { Translation.text(text, "ru") }
    }

    override suspend fun loadLinks(
        data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val document = page(PageRequest(data))
        return Playback.linksFromPage(name, mainUrl, document.baseUri(), document, emptyList(), subtitleCallback, callback)
    }
}

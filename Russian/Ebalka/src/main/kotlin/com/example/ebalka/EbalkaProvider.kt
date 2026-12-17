package com.example.ebalka

import com.cloudextensions.russian.ContentPolicy
import com.cloudextensions.russian.ImagePrefetch
import com.cloudextensions.russian.Metadata
import com.cloudextensions.russian.Network
import com.cloudextensions.russian.PageRequest
import com.cloudextensions.russian.Playback
import com.cloudextensions.russian.PosterRequests
import com.cloudextensions.russian.RequestLimits
import com.cloudextensions.russian.RussianProvider
import com.cloudextensions.russian.Section
import com.cloudextensions.russian.SiteSpec
import com.cloudextensions.russian.Translation
import com.cloudextensions.russian.VideoDetail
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

private const val NATIVE_SEARCH_MS = 3_400L
private const val CATALOGUE_DELAY_MS = 1_200L
private const val MIN_STEM_LENGTH = 4
private const val PUBLIC_LISTING_MS = 3_000L
private const val MAX_TOPIC_ROUTES = 3
private const val CATALOGUE_MIRROR_MS = 4_200L
private const val FRONT_PAGE_DELAY_MS = 700L
private const val ENGLISH_CATALOGUE_DELAY_MS = 1_300L
private const val ENGLISH_CATALOGUE_MS = 2_800L
private const val FRONT_PAGE_MS = 1_150L
private const val RUSSIAN_VIDEO_MS = 7_800L
private const val ENGLISH_VIDEO_DELAY_MS = 450L
private const val ENGLISH_VIDEO_MS = 2_900L
private const val OTHER_MIRROR_MS = 2_800L
private const val PRIMARY_VIDEO_MS = 7_500L
private const val PRIMARY_LISTING_MS = 4_000L
private const val VIDEO_MIRROR_DELAY_MS = 300L
private const val CATALOGUE_MIRROR_DELAY_MS = 1_600L
private const val MIRROR_STAGGER_MS = 125L
private const val COVER_CONCURRENCY = 20
private const val MAX_COVER_BYTES = 512_000
private const val COVER_READ_LIMIT = 512_001L
private const val MIN_COVER_BYTES = 512
private const val WEBP_MARKER_OFFSET = 8
private const val WEBP_MARKER_LENGTH = 4
private const val NANOS_PER_MS = 1_000_000L
private const val LEADING_COVERS = 3
private const val COVER_REQUEST_MS = 1_500L
private const val MAX_CACHED_COVERS = 500
private const val HOME_LISTING_MS = 5_200L
private const val HOME_TOTAL_NS = 5_600_000_000L
private const val COVER_BUDGET_NS = 950_000_000L
private const val MAX_SNAPSHOT_BYTES = 262_144
private const val SNAPSHOT_CARD_LIMIT = 24
private const val LIST_TRANSLATION_MS = 900L
private const val DETAIL_TRANSLATION_MS = 1250L

// Keep the provider lifecycle and its private helpers together.
@Suppress("TooManyFunctions")
class EbalkaProvider: RussianProvider(SiteSpec(
    id="Ebalka", title="Ebalka", origin="https://$DEFAULT_RUSSIAN_HOST",
    cards=".card_video", link="a[href]", titleSelector=".card__title", searchMode="get",
    searchContainer="#list_videos_videos_list_search_result",
    tagSelector=".video__tags-container a",
    descriptionSelector=".video__description", related="#list_videos_related_videos",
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
    override val requiresSearchReview = true
    override val relatedBudgetMillis = 2_800L
    override fun relatedCategoryUrls(document: Document) = publishedRelatedCategories(document)

    private val englishHost = "www.fuckingbear.com"
    private val russianHost = Regex("""(?:ebalko\.1bigboss\.top|(?:[0-9]*ebalka|ebalka[0-9]+)\.ru\.actor)""")
    private val mirrors = listOf(
        DEFAULT_RUSSIAN_HOST, "29ebalka.ru.actor", "39ebalka.ru.actor", "1ebalka.ru.actor", "ebalka1.ru.actor",
    )
    @Volatile private var catalogueHost: String? = null
    private val russianText = Regex("[А-Яа-яЁё]")

    override suspend fun searchRequest(term: String): PageRequest {
        val base = mainUrl.toHttpUrlOrNull() ?: return super.searchRequest(term)
        val url = base.newBuilder().encodedPath("/search/").query(null).addQueryParameter("q", term)
        val english = !russianText.containsMatchIn(term) && term.any { it in 'A'..'Z' || it in 'a'..'z' }
        if (russianHost.matches(base.host) && english) {
            url.host(englishHost)
        }
        return PageRequest(url.build().toString())
    }

    override suspend fun page(request: PageRequest): Document {
        val url = request.url.toHttpUrlOrNull() ?: return super.page(request)
        val target = russianVideoUrl(url) ?: url
        return when {
            isSearchUrl(url) -> searchPage(request, url)
            !russianHost.matches(target.host) -> super.page(request)
            videoId(target) != null -> videoPage(request, target)
            spec.sections.any { target.encodedPath.startsWith(it.path) } -> cataloguePage(request, target)
            else -> russianPage(request, target)
        }
    }

    private fun isSiteHost(url: HttpUrl) = russianHost.matches(url.host) || url.host == englishHost

    private fun isSearchUrl(url: HttpUrl) =
        isSiteHost(url) && url.encodedPath.trimEnd('/') == "/search" && url.queryParameter("q") != null

    private fun hasSearchCards(document: Document): Boolean =
        document.selectFirst(spec.searchContainer)?.selectFirst(spec.cards) != null

    private fun isSearchReply(document: Document, request: PageRequest): Boolean =
        isSearchResult(document, request) && document.attr("data-response-code") !in setOf("404", "410") &&
            (hasSearchCards(document) || Metadata.emptySearch(document, request))

    private suspend fun searchPage(request: PageRequest, url: HttpUrl): Document = coroutineScope {
        val host = catalogueHost ?: mainUrl.toHttpUrlOrNull()?.host?.takeIf(russianHost::matches)
            ?: DEFAULT_RUSSIAN_HOST
        val russian = async {
            RequestLimits.optional(NATIVE_SEARCH_MS) { russianPage(request, url.newBuilder().host(host).build()) }
        }
        val english = async {
            RequestLimits.optional(NATIVE_SEARCH_MS) {
                val alternate = request.copy(
                    url = url.newBuilder().host(englishHost).build().toString(),
                    headers = request.headers + ("Accept-Language" to "en-US,en;q=0.9"),
                )
                Network.cataloguePage(alternate, "https://$englishHost/").takeIf { isSearchReply(it, alternate) }
            }
        }
        val catalogue = async {
            delay(CATALOGUE_DELAY_MS)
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
        word.findAll(Translation.catalogueText(text)).map { match ->
            val token = match.value
            val stem = token.replace(ending, "")
            if (stem.length >= MIN_STEM_LENGTH) stem else token
        }.toSet()

    private suspend fun catalogueDocument(url: HttpUrl): Document? = RequestLimits.optional(PUBLIC_LISTING_MS) {
        val request = PageRequest(url.toString(), headers = mapOf("Accept-Language" to Network.RUSSIAN_LANGUAGE))
        Network.cataloguePage(request, "https://${url.host}/").takeIf {
            it.baseUri().toHttpUrlOrNull() == url
        }
    }

    private suspend fun searchPublicCatalogue(request: PageRequest, url: HttpUrl, host: String): Document? {
        val query = terms(url.queryParameter("q").orEmpty())
        if (url.queryParameterNames != setOf("q") || request.data != null || query.isEmpty()) return null
        val root = url.newBuilder().host(host).encodedPath("/").query(null).build()
        return catalogueResults(catalogueListings(root, query), url, host, query)
    }

    private data class Listings(val pages: List<Document>, val topicIds: Set<String>)

    private suspend fun catalogueListings(root: HttpUrl, query: Set<String>): Listings =
        coroutineScope {
            val tags = async { catalogueDocument(root.newBuilder().encodedPath("/tags/").build()) }
            val latest = async { catalogueDocument(root.newBuilder().encodedPath(LATEST_PATH).build()) }
            val directory = tags.await()
            val exactTopics = mutableSetOf<String>()
            val topics = directory?.select("a.tag_list[href], a.card__wrap[href^=/categories/]").orEmpty()
                .filter { link ->
                    val label = link.attr("title").ifBlank { link.ownText() }
                    if (terms(label.substringBefore('(')) == query) exactTopics.add(link.absUrl("href"))
                    terms(label).containsAll(query)
                }.mapNotNull { link ->
                    root.resolve(link.attr("href"))?.takeIf { address ->
                        address.host == root.host && address.isHttps && address.query == null &&
                            address.pathSegments.first() in setOf("tags", "categories")
                    }
                }.distinct().take(MAX_TOPIC_ROUTES)
            val first = latest.await()
            val next = first?.select("a.pagination__item[href]").orEmpty().mapNotNull { link ->
                root.resolve(link.attr("href"))?.takeIf { address ->
                    address.host == root.host && address.isHttps && address.query == null &&
                        address.pathSegments.first() == "latest-videos" &&
                        (address.pathSegments.getOrNull(1)?.toIntOrNull() ?: 0) in 2..CATALOGUE_SEARCH_PAGES
                }
            }.distinct()
            val otherListings = listOf("/most-popular/", "/top-rated/", "/tags/podborka-narezka-video/")
            val routes = (topics + next + otherListings.mapNotNull { root.resolve(it) }).distinct()
            val pages = listOfNotNull(first) + routes.map { async { catalogueDocument(it) } }.awaitAll().filterNotNull()
            Listings(pages, topicIds(pages.filter { it.baseUri() in exactTopics }))
        }

    // Some tag listings use /go/ for every link. Join their screenshot IDs to
    // real video links already present in the catalogue, never to the redirect.
    private val screenshotId = Regex("""/videos_screenshots/\d+/(\d+)/""")

    private fun topicIds(pages: List<Document>): Set<String> =
        pages.asSequence()
            .flatMap { it.select(spec.cards).asSequence() }
            .mapNotNull { card ->
                val src = card.selectFirst("a[href=/go/] img[src]")?.attr("src") ?: return@mapNotNull null
                screenshotId.find(src)?.groupValues?.get(1)
            }.toSet()

    private fun catalogueResults(listings: Listings, url: HttpUrl, host: String, query: Set<String>): Document? {
        val result = Document.createShell(url.newBuilder().host(host).build().toString())
        val grid = result.body().appendElement("div").attr("id", spec.searchContainer.removePrefix("#"))
        val seen = mutableSetOf<String>()
        var hasListing = false
        listings.pages.flatMap { it.select(spec.cards).toList() }.forEach { card ->
            val link = card.selectFirst(spec.link)?.absUrl("href")?.toHttpUrlOrNull()
            val id = link?.takeIf { it.host == host }?.let(::videoId) ?: return@forEach
            hasListing = true
            val title = card.selectFirst(spec.titleSelector)?.text().orEmpty()
            if ((id in listings.topicIds || terms(title).containsAll(query)) && seen.add(id)) grid.appendChild(card.clone())
        }
        return result.takeIf { hasListing }
    }

    private suspend fun cataloguePage(request: PageRequest, target: HttpUrl): Document = coroutineScope {
        val russian = async {
            RequestLimits.optional(CATALOGUE_MIRROR_MS) { russianPage(request, target, requireCards = true) }
        }
        val frontPage = if (target.encodedPath == LATEST_PATH && target.query == null) {
            async {
                delay(FRONT_PAGE_DELAY_MS)
                latestFromFrontPage(request, target)
            }
        } else null
        val fallback = async {
            delay(ENGLISH_CATALOGUE_DELAY_MS)
            val english = target.newBuilder().host(englishHost).build()
            RequestLimits.optional(ENGLISH_CATALOGUE_MS) {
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
            RequestLimits.optional(FRONT_PAGE_MS) {
                russianPage(request.copy(url = root.toString()), root, requireLatest = true)
            }?.let(::latestBlock)
        }
        val english = async {
            val address = root.newBuilder().host(englishHost).build()
            RequestLimits.optional(FRONT_PAGE_MS) {
                Network.cataloguePage(request.copy(url = address.toString()), address.toString())
                    .takeIf { document ->
                        val url = document.baseUri().toHttpUrlOrNull()
                        url?.host == englishHost && url.encodedPath == "/"
                    }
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
        val russian = async { RequestLimits.optional(RUSSIAN_VIDEO_MS) { russianPage(request, target) } }
        val fallback = async {
            delay(ENGLISH_VIDEO_DELAY_MS)
            RequestLimits.optional(ENGLISH_VIDEO_MS) {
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
            host != DEFAULT_RUSSIAN_HOST -> OTHER_MIRROR_MS
            videoId(url) != null -> PRIMARY_VIDEO_MS
            else -> PRIMARY_LISTING_MS
        }
        return RequestLimits.optional(timeout) { Network.page(localized, "https://$host/") }
    }

    private fun isRequestedVideo(document: Document, id: String): Boolean {
        val actual = document.baseUri().toHttpUrlOrNull() ?: return false
        return russianHost.matches(actual.host) && videoId(actual) == id &&
            document.selectFirst("h1.video__title") != null
    }

    override fun isSearchResult(document: Document, route: PageRequest): Boolean {
        val requested = route.url.toHttpUrlOrNull()
        val actual = document.baseUri().toHttpUrlOrNull()
        val term = requested?.queryParameter("q")
        return when {
            requested == null || actual == null -> false
            term == null -> true
            else -> isSearchUrl(actual) && actual.queryParameter("q") == term
        }
    }

    private fun matchesCatalogue(
        document: Document, actual: HttpUrl, url: HttpUrl, requireCards: Boolean, requireLatest: Boolean,
    ): Boolean {
        val pathMatches = actual.encodedPath.trimEnd('/') == url.encodedPath.trimEnd('/')
        val queryMatches = actual.queryParameter("q") == url.queryParameter("q")
        val language = document.selectFirst("html")?.attr("lang").orEmpty().substringBefore('-')
        if (!pathMatches || !queryMatches || !language.equals("ru", ignoreCase = true)) return false
        val hasCards = !requireCards || document.selectFirst(spec.cards) != null
        val hasLatest = !requireLatest || document.selectFirst(LATEST_BLOCK)?.selectFirst(spec.cards) != null
        return hasCards && hasLatest
    }

    private suspend fun russianPage(
        request: PageRequest, url: HttpUrl, requireCards: Boolean = false, requireLatest: Boolean = false,
    ): Document = coroutineScope {
        val video = videoId(url)
        val preferred = if (video != null) listOfNotNull(url.host, catalogueHost)
            else listOfNotNull(catalogueHost, url.host)
        val hosts = (preferred + mirrors).distinct()
        val replies = Channel<Document?>(hosts.size)
        val requests = hosts.mapIndexed { index, host ->
            launch {
                if (index > 0) {
                    val headStart = if (video != null && host != DEFAULT_RUSSIAN_HOST) VIDEO_MIRROR_DELAY_MS else 0L
                    val catalogueHeadStart = if (requireCards || requireLatest) CATALOGUE_MIRROR_DELAY_MS else 0L
                    delay(index * MIRROR_STAGGER_MS + headStart + catalogueHeadStart)
                }
                replies.send(requestMirror(request, url, host))
            }
        }
        try {
            selectMirror(replies, hosts.size, request, url, ListingRequirements(requireCards, requireLatest))
        } finally {
            requests.forEach { it.cancel() }
        }
    }

    private data class ListingRequirements(val cards: Boolean, val latest: Boolean)

    private suspend fun selectMirror(
        replies: Channel<Document?>, count: Int, request: PageRequest, url: HttpUrl,
        requirements: ListingRequirements,
    ): Document {
        val path = url.encodedPath.trimEnd('/')
        val video = videoId(url)
        var missing: Document? = null
        var emptySearch: Document? = null
        val search = path == "/search" && url.queryParameter("q") != null
        repeat(count) {
            val document = replies.receive() ?: return@repeat
            val actual = document.baseUri().toHttpUrlOrNull()?.takeIf { russianHost.matches(it.host) }
                ?: return@repeat
            if (document.attr("data-response-code") in setOf("404", "410")) {
                missing = missingResponse(document, actual, path, request.allowNotFound) ?: missing
                return@repeat
            }
            if (video != null) {
                if (!isRequestedVideo(document, video)) return@repeat
            } else {
                if (!matchesCatalogue(document, actual, url, requirements.cards, requirements.latest)) return@repeat
                if (search) {
                    if (!isSearchReply(document, request)) return@repeat
                    if (!hasSearchCards(document)) {
                        emptySearch = document
                        return@repeat
                    }
                }
                catalogueHost = actual.host
            }
            return document
        }
        return emptySearch ?: missing?.takeUnless { search }
            ?: throw ErrorLoadingException("Ebalka: русские зеркала сейчас не ответили на запрос.")
    }

    private fun missingResponse(document: Document, url: HttpUrl, path: String, allowed: Boolean): Document? =
        document.takeIf { allowed && url.encodedPath.trimEnd('/') == path }

    private fun videoId(url: HttpUrl): String? =
        url.pathSegments.getOrNull(1)?.takeIf {
            url.pathSegments.firstOrNull() == "videos" && it.isNotEmpty() && it.all(Char::isDigit)
        }

    private fun isEnglishVideo(url: HttpUrl): Boolean =
        url.host == englishHost && url.pathSegments.firstOrNull() == "video" &&
            url.pathSegments.getOrNull(1)?.toIntOrNull() != null

    private fun russianVideoUrl(url: HttpUrl): HttpUrl? {
        val base = mainUrl.toHttpUrlOrNull()?.takeIf { russianHost.matches(it.host) }
        if (base == null || !isEnglishVideo(url)) return null
        return url.newBuilder().host(base.host).setPathSegment(0, "videos").query(null).build()
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val result = super.search(query, page)
        return newSearchResponseList(localizeListing(result.items), result.hasNext)
    }

    private val coverSlots = Semaphore(COVER_CONCURRENCY)
    private val coverClient by lazy {
        com.lagradost.cloudstream3.app.baseClient.newBuilder().dispatcher(okhttp3.Dispatcher().apply {
            maxRequestsPerHost = COVER_CONCURRENCY
        }).build()
    }

    private suspend fun homeCover(card: SearchResponse): SearchResponse? {
        val movie = card as? MovieSearchResponse
        val image = movie?.posterUrl
        val id = movie?.url?.toHttpUrlOrNull()?.let(::videoId)
        val folder = ImagePrefetch.cacheDirectory()?.let { File(it, "ebalka-covers") }
        val file = id?.let { key -> folder?.let { File(it, "$key.jpg") } }
        return when {
            movie == null || image == null -> null
            id == null -> movie
            file != null && file.isFile && file.length() > MIN_COVER_BYTES ->
                movie.copy(posterUrl = file.toURI().toString(), posterHeaders = emptyMap())
            else -> downloadCover(movie, image, file)
        }
    }

    private suspend fun downloadCover(card: MovieSearchResponse, image: String, file: File?): SearchResponse? {
        val headers = card.posterHeaders.orEmpty()
        if (PosterRequests.confirmed(image, headers)) return card
        val request = okhttp3.Request.Builder().url(image)
        headers.forEach { (key, value) -> request.header(key, value) }
        val bytes = Network.read(request.build(), coverClient) { response ->
            coverBytes(response)
        }
        return bytes?.let {
            PosterRequests.decoded(image, headers)
            if (file == null) card else saveCover(card, file, it)
        }
    }

    private suspend fun saveCover(card: MovieSearchResponse, file: File, bytes: ByteArray): SearchResponse =
        withContext(Dispatchers.IO) {
            try {
                val folder = checkNotNull(file.parentFile)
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

    private fun coverBytes(response: okhttp3.Response): ByteArray? {
        val body = response.body ?: return null
        val source = body.source()
        val acceptable = response.isSuccessful && body.contentLength() <= MAX_COVER_BYTES
        return if (acceptable && !source.request(COVER_READ_LIMIT)) {
            source.readByteArray().takeIf(::isCoverImage)
        } else null
    }

    private fun isCoverImage(data: ByteArray): Boolean {
        if (data.size <= MIN_COVER_BYTES) return false
        val jpeg = data[0] == 0xff.toByte() && data[1] == 0xd8.toByte()
        val webp = String(data, WEBP_MARKER_OFFSET, WEBP_MARKER_LENGTH, Charsets.US_ASCII) == "WEBP"
        return jpeg || webp
    }

    private suspend fun withHomeCovers(cards: List<SearchResponse>, deadline: Long): List<SearchResponse> {
        val accepted = java.util.concurrent.ConcurrentHashMap<String, SearchResponse>()
        RequestLimits.optional(((deadline - System.nanoTime()) / NANOS_PER_MS).coerceAtLeast(1)) {
            coroutineScope {
                // Only the visible covers compete with category requests during startup.
                cards.take(LEADING_COVERS).map { card ->
                    async {
                        coverSlots.withPermit {
                            RequestLimits.optional(COVER_REQUEST_MS) { homeCover(card) }
                                ?.let { accepted[card.url] = it }
                        }
                    }
                }.awaitAll()
            }
        }
        // Keep the published image URL for CloudStream to load after a slow prefetch.
        val ready = cards.mapNotNull { accepted[it.url] }
        val pending = cards.filter { it.url !in accepted.keys && !it.posterUrl.isNullOrBlank() }
        return ready + pending
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val started = System.nanoTime()
        if (page == 1 && request.data == LATEST_PATH) withContext(Dispatchers.IO) {
            ImagePrefetch.cacheDirectory()?.let { File(it, "ebalka-covers") }?.listFiles()
                ?.filter { it.extension == "jpg" }?.sortedByDescending { it.lastModified() }
                ?.forEachIndexed { index, file ->
                    val expired = System.currentTimeMillis() - file.lastModified() > HOME_SNAPSHOT_MAX_AGE_MS
                    if (index >= MAX_CACHED_COVERS || expired) file.delete()
                }
        }
        val result = RequestLimits.optional(HOME_LISTING_MS) { super.getMainPage(page, request) }
        val deadline = minOf(started + HOME_TOTAL_NS, System.nanoTime() + COVER_BUDGET_NS)
        val rows = result?.items.orEmpty().mapNotNull { row ->
            coroutineScope {
                val localized = async { localizeListing(row.list).associateBy { it.url } }
                val visible = withHomeCovers(row.list, deadline)
                val titles = localized.await()
                if (visible.isEmpty()) null else row.copy(list = visible.map { card ->
                    val title = titles[card.url]?.name
                    if (card is MovieSearchResponse && title != null && title != card.name)
                        card.copy(name = title) else card
                })
            }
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

    private suspend fun readHomeSnapshot(file: File, request: MainPageRequest, deadline: Long): HomePageResponse =
        withContext(Dispatchers.IO) {
            val empty = newHomePageResponse(emptyList(), false)
            if (!file.isFile || file.length() !in 1..MAX_SNAPSHOT_BYTES ||
                System.currentTimeMillis() - file.lastModified() !in 0..HOME_SNAPSHOT_MAX_AGE_MS) {
                return@withContext empty
            }
            val data = try { JSONObject(file.readText()) } catch (_: IOException) { return@withContext empty }
            catch (_: org.json.JSONException) { return@withContext empty }
            val cards = data.optJSONArray("cards")?.takeIf { data.optString("route") == request.data }
                ?: return@withContext empty
            val visible = (0 until cards.length()).mapNotNull { index ->
                cards.optJSONObject(index)?.let(::snapshotCard)
            }
            val checked = withHomeCovers(visible, deadline)
            if (checked.isEmpty()) empty else newHomePageResponse(request.name, checked, false)
        }

    private fun snapshotCard(card: JSONObject): SearchResponse? {
        return run snapshot@ {
            val url = card.optString("url")
            val address = url.toHttpUrlOrNull() ?: return@snapshot null
            val russianVideo = russianHost.matches(address.host) && videoId(address) != null
            val englishVideo = address.host == englishHost && address.pathSegments.firstOrNull() == "video"
            if (!russianVideo && !englishVideo) return@snapshot null
            val name = card.optString("title")
            val tags = card.optJSONArray("tags") ?: JSONArray()
            val labels = (0 until tags.length()).map(tags::optString)
            if (name.isBlank() || !ContentPolicy.accepts(name, labels, source = spec.id)) {
                return@snapshot null
            }
            newMovieSearchResponse(name, url, TvType.NSFW) {
                posterUrl = Metadata.imageUrl(url, card.optString("poster"))
                posterHeaders = Network.imageHeaders(posterUrl, url)
            }
        }
    }

    private suspend fun saveHomeSnapshot(file: File, route: String, cards: List<SearchResponse>) =
        withContext(Dispatchers.IO) {
            val entries = cards.take(SNAPSHOT_CARD_LIMIT).map { card ->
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
        val translated = RequestLimits.optional(LIST_TRANSLATION_MS) { Translation.text(batch, "ru") }
            ?.split('|')?.map(String::trim)?.takeIf { it.size == foreign.size }
        val titles = foreign.map { it.url }.zip(translated.orEmpty()).toMap()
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
        else -> RequestLimits.optional(DETAIL_TRANSLATION_MS) { Translation.text(text, "ru") }
    }

    override suspend fun loadLinks(
        data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val document = page(PageRequest(data))
        return Playback.linksFromPage(
            name, mainUrl, document.baseUri(), document, emptyList(), subtitleCallback, callback,
        )
    }
}

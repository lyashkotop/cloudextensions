package com.lagradost

// Adapted from the Kotlin files supplied by the repository owner (package com.CXXX).
import com.cloudextensions.russian.*
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.io.File
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import org.jsoup.nodes.Document

class NoodleMagazineProvider(cacheDirectory: File?): MainAPI(),SearchPolicy,NoodlePosterSource,SearchMetadataSource {
    constructor() : this(ImagePrefetch.cacheDirectory())

    private val descriptionFooter = Regex("""(?iu)(?:^|\s+)watch\s+sex\s+video\b.*?\bonline[.!…]?\s*$""")
    private val homeCache = cacheDirectory?.let { NoodleHomeCache(File(it, "noodle-home-v2")) }
    private val homeDetailPermits = Semaphore(4)
    private val homemade = "домашнее/сливы/настоящее"
    override val preferredTitleLanguage = "ru"
    override val reuseConfirmedPosters = true
    override val fastHomeCovers = true
    override var mainUrl="https://tyler-brown.com"
    override var name="Noodle Magazine"
    override var lang="ru"
    override val supportedTypes=setOf(TvType.NSFW)
    override val hasMainPage=true
    override val hasQuickSearch=false
    override val hasDownloadSupport=true
    override val mainPage = mainPageOf(
        "разделась" to "Разделась",
        "bdsm" to "БДСМ",
        homemade to "Домашнее",
        "рабыня" to "Рабыня",
        "spanking" to "Порка",
        "унижение" to "Унижение",
        "заставил заставили" to "Заставили",
        "студентки" to "Студентки",
    )
    private val spec get()=SiteSpec("NoodleMagazine",name,mainUrl,"#list_videos div.item","a[href]","div.i_info div.title",emptyList(),tagSelector="#videoTagsBar a.vtag",descriptionSelector=".l_info .description",titleLanguage=preferredTitleLanguage)
    private val homeOrigin = "https://hot.tyler-brown.com"
    private val homeMirror = "https://noodlemagazine.com"
    @Volatile private var preferredHomeOrigin = homeOrigin
    private val catalogueHosts = setOf("noodlemagazine.com", "tyler-brown.com", "hot.tyler-brown.com")
    private val homePages = NoodleCatalogue()
    private val homeOrders = ConcurrentHashMap<String, List<Int>>()
    private val refreshScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshing = ConcurrentHashMap.newKeySet<String>()
    private val refreshPermits = Semaphore(2)
    private val homeCoverPermits = Semaphore(12)
    private val homeDirectCoverPermits = Semaphore(6)
    private val homeLookAheadPermits = Semaphore(2)
    private val backgroundCoverPermits = Semaphore(3)
    private val recentHomeCards = Collections.synchronizedMap(BoundedMap<String, Long>(512))
    private val homeCoverDownloads = ConcurrentHashMap<String, Deferred<Unit>>()
    private data class PreparedHomePage(val number: Int, val cards: Deferred<List<VideoCard>?>)
    private val homeLookAhead = ConcurrentHashMap<String, PreparedHomePage>()

    private fun coverDownload(card: VideoCard, background: Boolean = false): Deferred<Unit>? {
        if (NoodleCoverCache.cached(card.url, home = true) != null) return null
        val key = NoodleCatalogue.identity(card.url)
        val download = homeCoverDownloads.computeIfAbsent(key) {
            refreshScope.async {
                val permits = when {
                    background -> backgroundCoverPermits
                    NoodlePosters.hasDirectThumbnail(card.poster) -> homeDirectCoverPermits
                    else -> homeCoverPermits
                }
                permits.withPermit {
                    NoodlePosters.importHomeThumbnail(card.url, card.poster)
                    val poster = NoodlePosters.homeListingImage(card.url, card.poster)
                    NoodlePosters.importHomeThumbnail(card.url, poster)
                    val headers = Network.imageHeaders(poster, referer(card.url))
                    if (NoodleCoverCache.cached(card.url, home = true) == null) {
                        ImagePrefetch.warm(poster, headers)
                        RequestLimits.optional(if (background) 6500 else 7500) {
                            resolveHomePoster(card.url, card.poster, Network.imageHeaders(card.poster, referer(card.url)))
                        }
                    }
                }
                Unit
            }
        }
        download.invokeOnCompletion { homeCoverDownloads.remove(key, download) }
        return download
    }

    private fun warmHomeCovers(cards: List<VideoCard>): Deferred<Unit>? {
        if (homeCache == null || cards.isEmpty()) return null
        return refreshScope.async {
            for (batch in cards.chunked(3)) {
                batch.mapNotNull { coverDownload(it, background = true) }.awaitAll()
            }
        }
    }

    private fun prepareNextScrollPage(section: String, number: Int) {
        if (homeCache == null) return
        homeLookAhead.remove(section)?.cards?.cancel()
        val prepared = refreshScope.async {
            delay(750)
            val next = homeLookAheadPermits.withPermit {
                RequestLimits.optional(5500) { homeCards(section, number) }
            }
            if (next != null) warmHomeCovers(next)
            next
        }
        homeLookAhead[section] = PreparedHomePage(number, prepared)
    }

    private suspend fun homeResponses(cards: List<VideoCard>): List<SearchResponse> {
        val candidates = cards.filter(::allowsHomeCard)
        val markedAt = System.nanoTime()
        for (card in candidates) recentHomeCards[NoodleCatalogue.identity(card.url)] = markedAt
        if (homeCache != null) {
            val downloads = candidates.mapNotNull { coverDownload(it) }
            if (downloads.isNotEmpty()) withTimeoutOrNull(5600) { downloads.awaitAll() }
        }
        val responses = candidates.map { card ->
            val local = NoodleCoverCache.cached(card.url, home = true)
            val poster = local ?: NoodlePosters.homeListingImage(card.url, card.poster)
            newMovieSearchResponse(card.title, card.url, TvType.NSFW) {
                posterUrl = poster
                posterHeaders = if (local != null) emptyMap() else Network.imageHeaders(poster, referer(card.url))
            }
        }
        val (ready, pending) = responses.partition { it.posterUrl?.startsWith("file:") == true }
        return ready + pending
    }

    // Prepare a different page for the next visit without changing the current scroll order.
    private fun prepareNextVisit(section: String, shown: Int) {
        val cache = homeCache ?: return
        if (!refreshing.add(section)) return
        refreshScope.launch {
            try {
                delay(1000) // Give visible posters first use of the connection.
                refreshPermits.withPermit {
                    val next = (1..9).filter { it != shown }.random()
                    val cards = RequestLimits.optional(8000) { homeCards(section, next) }
                    if (!cards.isNullOrEmpty()) {
                        val reviewed = reviewHomeCards(cards, 2000)
                        val downloads = warmHomeCovers(reviewed)
                        withTimeoutOrNull(7000) { downloads?.await() }
                        val current = cache.read(section)
                        fun readyCount(cards: List<VideoCard>) =
                            cards.count { NoodleCoverCache.cached(it.url, home = true) != null }
                        if (readyCount(reviewed) >= readyCount(current?.cards.orEmpty())) {
                            cache.write(section, next, reviewed.map { card ->
                                card.copy(poster = NoodlePosters.homeListingImage(card.url, card.poster))
                            })
                        }
                    }
                }
            } finally {
                refreshing.remove(section)
            }
        }
    }

    private val searchPages = NoodleCatalogue()
    private fun route(query:String,page:Int,origin:String=mainUrl)=PageRequest("$origin/video/"+URLEncoder.encode(query,"UTF-8").replace("+","%20")+"?p="+(page-1),allowNotFound=true)
    private fun referer(url: String): String {
        val address = url.toHttpUrlOrNull()
        return if (address != null && address.host in catalogueHosts) "${address.scheme}://${address.host}/"
        else "$mainUrl/"
    }

    private suspend fun document(request: PageRequest, home: Boolean = false, language: String = "ru"): Document {
        val accept = if (language == "en") "en-US,en;q=0.9" else Network.RUSSIAN_LANGUAGE
        val localized = request.copy(headers = request.headers + mapOf("Cookie" to "ui_lang=$language", "Accept-Language" to accept))
        val referer = referer(request.url)
        return if (home) Network.cataloguePage(localized, referer) else Network.page(localized, referer)
    }
    private fun response(card:VideoCard):SearchResponse=newMovieSearchResponse(card.title,card.url,TvType.NSFW){posterUrl=card.poster;posterHeaders=Network.headers(referer(card.url))}
    private suspend fun results(query: String, page: Int): List<SearchResponse> {
        val english = query.any { it in 'A'..'Z' || it in 'a'..'z' } && query.none { it in 'А'..'я' || it == 'Ё' || it == 'ё' }
        val language = if (english) "en" else "ru"
        val origin = if (!english && mainUrl == "https://tyler-brown.com") homeOrigin else mainUrl
        val request = route(query, page, origin)
        val result = RequestLimits.optional(5000) { document(request, language = language) }
            ?: document(route(query, page, homeMirror), language = language)
        return Metadata.searchCards(result, spec.copy(titleLanguage = language), request).map(::response)
    }
    override suspend fun getMainPage(page:Int,request:MainPageRequest):HomePageResponse {
        val section = mainPage.firstOrNull { it.data == request.data }
        if (page < 1 || section == null) return newHomePageResponse(emptyList(), false)
        var sourceHasMore = false
        val cards = homePages.page(section.data, page) {
            val cached = if (page == 1) homeCache?.read(section.data) else null
            if (cached != null) {
                homeOrders[section.data] = listOf(cached.number) + (1..9).filter { it != cached.number }.shuffled()
                val visible = cached.cards.filter(::allowsHomeCard)
                sourceHasMore = cached.cards.isNotEmpty()
                val ready = homeResponses(visible)
                prepareNextScrollPage(section.data, homeOrders[section.data]?.getOrNull(1) ?: 2)
                prepareNextVisit(section.data, cached.number)
                return@page ready
            }
            val order = homeOrders.compute(section.data) { _, previous ->
                if (page != 1 && previous != null) previous
                else (1..9).shuffled().let {
                    if (it.first() == previous?.firstOrNull()) it.drop(1) + it.first() else it
                }
            }!!
            val sourcePage = order.getOrNull(page - 1) ?: page
            if (page != 1) {
                val prepared = homeLookAhead.remove(section.data)
                val cachedPage = if (prepared?.number == sourcePage) {
                    withTimeoutOrNull(250) { prepared.cards.await() }
                } else {
                    prepared?.cards?.cancel()
                    null
                }
                val listed = cachedPage ?: homeCards(section.data, sourcePage)
                sourceHasMore = listed.isNotEmpty()
                val ready = homeResponses(listed)
                if (listed.isNotEmpty()) prepareNextScrollPage(section.data, order.getOrNull(page) ?: page + 1)
                return@page ready
            }
            val (shownPage, listed) = firstHomePage(section.data, sourcePage)
            sourceHasMore = listed.isNotEmpty()
            if (shownPage != sourcePage) homeOrders[section.data] = listOf(1) + (2..9).shuffled()

            val reviewed = reviewHomeCards(listed, 350)
            val ready = homeResponses(reviewed)
            prepareNextScrollPage(section.data, homeOrders[section.data]?.getOrNull(1) ?: 2)
            if (reviewed.isNotEmpty()) {
                refreshScope.launch {
                    homeCache?.write(section.data, shownPage, reviewed)
                    prepareNextVisit(section.data, shownPage)
                }
            }
            ready
        }
        return newHomePageResponse(section.name, cards, sourceHasMore || cards.isNotEmpty())
    }

    private suspend fun firstHomePage(section: String, randomPage: Int): Pair<Int, List<VideoCard>> = coroutineScope {
        if (randomPage == 1) return@coroutineScope 1 to homeCards(section, 1)

        suspend fun fetch(page: Int) = RequestLimits.optional(7000) { homeCards(section, page) }
        val random = async { fetch(randomPage) }
        val first = async {
            delay(950)
            fetch(1)
        }
        val (page, cards) = select {
            random.onAwait { randomPage to it }
            first.onAwait { 1 to it }
        }
        val other = if (page == randomPage) first else random
        if (!cards.isNullOrEmpty()) {
            other.cancel()
            return@coroutineScope page to cards
        }
        val remaining = other.await()
        if (remaining != null) return@coroutineScope (if (page == randomPage) 1 else randomPage) to remaining
        if (cards != null) return@coroutineScope page to cards
        throw ErrorLoadingException("Noodle Magazine: каталог не ответил для раздела «$section»")
    }

    private fun allowsHomeCard(card: VideoCard): Boolean =
        ContentPolicy.accepts(card.title, card.tags, source = "NoodleMagazine")

    private suspend fun reviewHomeCards(cards: List<VideoCard>, budget: Long): List<VideoCard> = coroutineScope {
        if (cards.isEmpty()) return@coroutineScope cards
        val batch = cards.take(10).map { card ->
            async {
                val page = RequestLimits.optional(budget) {
                    homeDetailPermits.withPermit { document(PageRequest(card.url, allowNotFound = true)) }
                } ?: return@async card to false
                if (page.attr("data-response-code") in setOf("404", "410")) return@async null
                rememberNoodlePosters(card.url, page)
                val detail = Metadata.detail(page, spec)
                if (detail.title.isBlank()) return@async card to false
                val tags = (card.tags + detail.tags).distinct()
                if (!ContentPolicy.accepts(detail.title, tags, detail.description, source = "NoodleMagazine")) {
                    null
                } else card.copy(title = detail.title, poster = NoodlePosters.homeListingImage(card.url, card.poster ?: detail.poster), tags = tags) to true
            }
        }.awaitAll().filterNotNull()
        // Prioritize reviewed cards while keeping cards whose detail pages timed out.
        val (reviewed, unchecked) = batch.partition { it.second }
        (reviewed + unchecked).map { it.first } + cards.drop(10)
    }

    private suspend fun homeCards(category: String, page: Int): List<VideoCard> =
        if (category == homemade) groupedHomeCards(page) else homeCategoryCards(category, page).shuffled()

    private suspend fun groupedHomeCards(page: Int, home: Boolean = true): List<VideoCard> = coroutineScope {
        val sections = homemade.split('/')
        val feeds = sections.map { term ->
            async {
                RequestLimits.optional(if (home) 3500 else 6500) {
                    if (home) homeCategoryCards(term, page) else categoryCards(term, page)
                }
            }
        }.awaitAll()
        if (feeds.all { it == null }) throw ErrorLoadingException("Noodle Magazine: каталог не ответил для раздела «Домашнее»")
        // Round robin gives each of the three catalogues space at the start of the row.
        val shuffled = feeds.map { it.orEmpty().shuffled() }
        (0 until shuffled.maxOf { it.size }).flatMap { index -> shuffled.mapNotNull { it.getOrNull(index) } }
            .distinctBy { it.url.toHttpUrlOrNull()?.encodedPath ?: it.url }
    }

    private suspend fun homeCategoryCards(category: String, page: Int): List<VideoCard> = coroutineScope {
        suspend fun fetch(origin: String) =
            RequestLimits.optional(7000) { categoryCards(category, page, origin, home = true) }

        val preferred = preferredHomeOrigin
        val alternate = if (preferred == homeOrigin) homeMirror else homeOrigin
        val primary = async { fetch(preferred) }
        val mirror = async {
            // Hedge a stalled request or try the mirror after a transport failure.
            val cards = withTimeoutOrNull(700) { primary.await() }
            if (cards == null) fetch(alternate) else null
        }
        val (first, remaining, origin) = select {
            primary.onAwait { Triple(it, mirror, preferred) }
            mirror.onAwait { Triple(it, primary, alternate) }
        }
        if (first != null) {
            preferredHomeOrigin = origin
            remaining.cancel()
            return@coroutineScope first
        }
        val second = remaining.await()
        second?.also { preferredHomeOrigin = if (origin == preferred) alternate else preferred }
            ?: throw ErrorLoadingException("Noodle Magazine: каталог не ответил для раздела «$category»")
    }

    private suspend fun categoryCards(
        category: String, page: Int, origin: String = mainUrl, home: Boolean = false,
    ): List<VideoCard> {
        val request = if (category.startsWith("/")) {
            val separator = if (category.contains('?')) "&" else "?"
            PageRequest("$origin$category${separator}p=${page - 1}", allowNotFound = true)
        } else route(category, page, origin)
        val pageDocument = document(request, home)
        if (home) {
            val expected = request.url.toHttpUrlOrNull() ?: return emptyList()
            val actual = pageDocument.baseUri().toHttpUrlOrNull() ?: return emptyList()
            if (expected.pathSegments.dropLastWhile { it.isEmpty() } != actual.pathSegments.dropLastWhile { it.isEmpty() } ||
                actual.host !in catalogueHosts
            ) throw ErrorLoadingException("Noodle Magazine: сайт перенаправил на другую страницу")
        }
        if (Metadata.emptySearch(pageDocument, request)) return emptyList()
        return Metadata.cards(pageDocument, spec)
    }

    override suspend fun searchCategoryPage(category: String, page: Int): SearchResponseList {
        val cards = if (category == homemade) groupedHomeCards(page, home = false) else categoryCards(category, page)
        return newSearchResponseList(cards.map(::response), cards.isNotEmpty())
    }
    override suspend fun search(query:String):List<SearchResponse> = search(query,1).items
    override suspend fun quickSearch(query:String):List<SearchResponse> = search(query,1).items
    override suspend fun search(query:String,page:Int):SearchResponseList {
        val input=Metadata.clean(query)
        if(input.isBlank()||page<1)return newSearchResponseList(emptyList(),false)
        val fresh = searchPages.page(input, page) { results(input, page) }
        return newSearchResponseList(fresh, fresh.isNotEmpty())
    }
    override fun listingPoster(poster: String?): String? = NoodlePosters.listingImage(poster)
    override fun cachedCover(url: String): String? = NoodleCoverCache.cached(url)
    override fun cachedHomeThumbnail(url: String): String? = NoodleCoverCache.cached(url, home = true)
    override fun isRecentHomeCard(url: String): Boolean = recentHomeCards[NoodleCatalogue.identity(url)]?.let {
        System.nanoTime() - it < 120_000_000_000L
    } == true
    override suspend fun resolvePoster(url: String, poster: String?, headers: Map<String, String>): String? =
        NoodlePosters.resolve(this, url, poster, headers)
    override suspend fun resolveHomePoster(url: String, poster: String?, headers: Map<String, String>): String? =
        NoodlePosters.resolve(this, url, poster, headers, fastHome = fastHomeCovers) {
            document(PageRequest(url, headers = mapOf("Cache-Control" to "no-cache")))
        }
    override fun rememberNoodlePosters(url: String, page: Document) {
        NoodlePosters.remember(url, page)
    }

    override suspend fun posterPage(url: String): Document = document(PageRequest(url), home = isRecentHomeCard(url))

    override suspend fun searchMetadata(url: String): VideoDetail {
        val page = document(PageRequest(url))
        rememberNoodlePosters(url, page)
        return Metadata.detail(page, spec)
    }
    override suspend fun fullTitle(url:String):String? = searchMetadata(url).title
    override suspend fun load(url:String):LoadResponse {
        val page=document(PageRequest(url));val detail=Metadata.detail(page,spec)
        rememberNoodlePosters(url, page)
        val poster = if (isRecentHomeCard(url)) {
            NoodlePosters.homeListingImage(url, detail.poster)?.let { Metadata.rememberPoster(url, it) }
                ?: detail.poster
        } else detail.poster
        if(detail.title.isBlank())throw ErrorLoadingException("Video title is missing")
        if(!ContentPolicy.accepts(detail.title,detail.tags))throw ErrorLoadingException("Video hidden by category filter")
        val relatedBlock = page.selectFirst("#list_videos_related_videos_items, #list_videos")
        var related = NoodleCatalogue.distinct(
            relatedBlock?.let { Metadata.cards(it, spec.copy(cards = "div.item")).map(::response) }.orEmpty(), url,
        )
        if (related.isEmpty()) {
            val terms = detail.tags.filter { ContentPolicy.accepts(it) }.distinctBy(String::lowercase).take(2)
                .ifEmpty { listOf(detail.title).filter { it.count(Char::isLetter) >= 8 } }
            related = coroutineScope {
                val matches = terms.map { tag -> async { RequestLimits.optional(950) { results(tag, 1) }.orEmpty() } }
                    .awaitAll().flatten()
                NoodleCatalogue.distinct(matches, url)
            }
        }
        return newMovieLoadResponse(detail.title,url,TvType.NSFW,url){
            posterUrl=poster;posterHeaders=Network.headers(referer(url));plot=Metadata.plot(detail).replaceFirst(descriptionFooter, "").trimEnd();tags=detail.tags;recommendations=related
            applyVideoDuration(detail.duration)
        }
    }
    override suspend fun loadLinks(
        data: String, isCasting: Boolean, subtitleCallback: (SubtitleFile) -> Unit, callback: (ExtractorLink) -> Unit,
    ): Boolean = NoodlePlayback.links(name, document(PageRequest(data)), data, "", callback)

    override fun getVideoInterceptor(extractorLink:ExtractorLink):Interceptor=Interceptor{chain->
        val original=chain.request();val headers=Headers.Builder().add("User-Agent",NoodlePlayback.USER_AGENT)
        // Retain byte ranges for seeking while using the source's required player identity.
        for(name in listOf("Range","If-Range"))original.header(name)?.let{headers.add(name,it)}
        chain.proceed(original.newBuilder().headers(headers.build()).build())
    }
}

package com.lagradost

// Adapted from the Kotlin files supplied by the repository owner (package com.CXXX).
import com.cloudextensions.russian.*
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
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

    private val homeCache = cacheDirectory?.let { NoodleHomeCache(File(it, "noodle-home-v2")) }
    private val homeDetailPermits = Semaphore(4)
    private val homePosters = NoodleHomePosters(cacheDirectory) { url -> document(PageRequest(url), home = true) }
    private val nextHomeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nextHomePermits = Semaphore(4)
    private val homeTailJobs = ConcurrentHashMap<String, Job>()
    private val currentCoverJobs = ConcurrentHashMap<String, Deferred<List<VideoCard>?>>()
    private val nextHomePages = ConcurrentHashMap<String, Deferred<Pair<Int, List<VideoCard>>?>>()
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
    private val homeOrigin = "https://tyler-brown.com"
    private val homeMirror = "https://noodlemagazine.com"
    @Volatile private var preferredHomeOrigin = homeMirror
    private val catalogueHosts = setOf("noodlemagazine.com", "tyler-brown.com", "hot.tyler-brown.com")
    private val homePages = NoodleCatalogue()
    private val homeOrders = ConcurrentHashMap<String, List<Int>>()
    private val visitedHomePages = ConcurrentHashMap<String, MutableSet<Int>>()
    private val searchPages = NoodleCatalogue()
    private fun route(query:String,page:Int,origin:String=mainUrl)=PageRequest("$origin/video/"+URLEncoder.encode(query,"UTF-8").replace("+","%20")+"?p="+(page-1),allowNotFound=true)
    private fun referer(url: String): String {
        val address = url.toHttpUrlOrNull()
        return if (address != null && address.host in catalogueHosts) "${address.scheme}://${address.host}/"
        else "$mainUrl/"
    }

    private suspend fun document(request: PageRequest, home: Boolean = false): Document {
        val localized = request.copy(headers = mapOf("Cookie" to "ui_lang=ru", "Accept-Language" to Network.RUSSIAN_LANGUAGE))
        val referer = referer(request.url)
        return if (home) Network.cataloguePage(localized, referer) else Network.page(localized, referer)
    }
    private fun response(card:VideoCard):SearchResponse=newMovieSearchResponse(card.title,card.url,TvType.NSFW){posterUrl=card.poster;posterHeaders=Network.headers(referer(card.url))}
    private suspend fun results(query:String,page:Int):List<SearchResponse>{val request=route(query,page);return Metadata.searchCards(document(request),spec,request).map(::response)}
    override suspend fun getMainPage(page:Int,request:MainPageRequest):HomePageResponse {
        val section = mainPage.firstOrNull { it.data == request.data }
        if (page < 1 || section == null) return newHomePageResponse(emptyList(), false)
        val cards = homePages.page(section.data, page) {
            if (page != 1) {
                val sourcePage = homeOrders[section.data]?.getOrNull(page - 1) ?: page
                val listed = homeCards(section.data, sourcePage)
                return@page prepareVisiblePosters(section.data, listed).map(::homeResponse)
            }
            val cached = homeCache?.read(section.data)
            val previousPage = homeOrders[section.data]?.firstOrNull() ?: cached?.number
            val visited = visitedHomePages.computeIfAbsent(section.data) { mutableSetOf() }
            if (visited.size == 9) visited.clear()
            if (previousPage != null) visited.add(previousPage)
            val unseen = (1..9).filterNot(visited::contains).shuffled()
            val order = unseen + visited.shuffled()
            val previousCards = cached?.cards.orEmpty().mapTo(hashSetOf()) { NoodleCatalogue.identity(it.url) }
            val prepared = nextHomePages.remove(section.data)
            val prefetched = prepared?.let { task ->
                withTimeoutOrNull(300) { task.await() }?.takeIf { it.first in unseen }
                    .also { if (it == null) task.cancel() }
            }
            val chosen = prefetched ?: randomFirstPage(section.data, order.filter { it != previousPage }, previousCards)
                ?.let { (number, listed) ->
                    number to prepareHomeCards(listed, previousCards) { prepareVisiblePosters(section.data, it) }
                } ?: return@page emptyList()

            val (shown, cards) = chosen
            visited.add(shown)
            homeOrders[section.data] = listOf(shown) + order.filter { it != shown }
            homeCache?.write(section.data, shown, cards)
            val next = (1..9).filterNot(visited::contains).shuffled()
            prefetchNextHome(section.data, next.ifEmpty { (1..9).filter { it != shown }.shuffled() }, cards)
            cards.map(::homeResponse)
        }
        warmHomeTail(section.data, cards)
        return newHomePageResponse(section.name,cards,cards.isNotEmpty())
    }

    private fun warmHomeTail(section: String, cards: List<SearchResponse>) {
        if (cards.size <= NoodleHomePosters.LEADING_COVERS) return
        homeTailJobs.remove(section)?.cancel()
        homeTailJobs[section] = nextHomeScope.launch {
            delay(700)
            for (batch in cards.drop(NoodleHomePosters.LEADING_COVERS).chunked(8)) {
                ImagePrefetch.warm(batch)
                delay(550)
            }
        }
    }

    private suspend fun prepareVisiblePosters(section: String, cards: List<VideoCard>): List<VideoCard> {
        val ordered = homePosters.readyFirst(cards)
        if (ordered.take(NoodleHomePosters.LEADING_COVERS).all { homePosters.cached(it) != null }) return ordered
        currentCoverJobs.remove(section)?.cancel()
        val pending = nextHomeScope.async {
            RequestLimits.optional(5000) { homePosters.prepare(ordered) }
        }
        currentCoverJobs[section] = pending
        // Keep catalogue rendering independent of a stalled image CDN.
        val wait = if (section == homemade) 2300L else 1700L
        return withTimeoutOrNull(wait) { pending.await() } ?: homePosters.readyFirst(ordered)
    }

    private suspend fun prepareHomeCards(
        listed: List<VideoCard>, previous: Set<String>, preparePosters: suspend (List<VideoCard>) -> List<VideoCard>,
    ): List<VideoCard> = coroutineScope {
        val (fresh, repeated) = listed.shuffled().partition { NoodleCatalogue.identity(it.url) !in previous }
        val ordered = fresh + repeated
        val listingPosters = ordered.associate { it.url to it.poster }
        val metadata = async { reviewHomeCards(ordered, 750).associateBy { it.url } }
        val images = preparePosters(ordered)
        val details = metadata.await()
        images.mapNotNull { card ->
            details[card.url]?.let { reviewed ->
                if (card.poster == listingPosters[card.url]) reviewed else reviewed.copy(poster = card.poster)
            }
        }
    }

    private fun prefetchNextHome(section: String, unseen: List<Int>, current: List<VideoCard>) {
        if (current.isEmpty()) return
        val previous = current.mapTo(hashSetOf()) { NoodleCatalogue.identity(it.url) }
        nextHomePages[section] = nextHomeScope.async {
            delay(900)
            RequestLimits.optional(7500) {
                val page = nextHomePermits.withPermit { randomFirstPage(section, unseen, previous) }
                page?.let { (number, listed) ->
                    number to prepareHomeCards(listed, previous) { ordered ->
                        RequestLimits.optional(3800) { homePosters.prepare(ordered, prefetch = true) }
                            ?: homePosters.readyFirst(ordered)
                    }
                }
            }
        }
    }

    private suspend fun randomFirstPage(
        section: String, order: List<Int>, previous: Set<String>,
    ): Pair<Int, List<VideoCard>>? = coroutineScope {
        suspend fun fetch(number: Int) = RequestLimits.optional(4000) { homeCards(section, number) }
            ?.takeIf { cards -> cards.any { NoodleCatalogue.identity(it.url) !in previous } }
            ?.let { number to it }

        if (order.size == 1) return@coroutineScope fetch(order.single())
        val first = async { fetch(order[0]) }
        val second = async {
            delay(850)
            fetch(order[1])
        }
        val (ready, other) = select {
            first.onAwait { it to second }
            second.onAwait { it to first }
        }
        if (ready != null) {
            other.cancel()
            return@coroutineScope ready
        }
        other.await() ?: coroutineScope {
            val fallback = order.drop(2).map { number ->
                async { RequestLimits.optional(2600) { fetch(number) } }
            }
            try {
                val pending = fallback.toMutableList()
                while (pending.isNotEmpty()) {
                    val (task, result) = select {
                        pending.forEach { task -> task.onAwait { task to it } }
                    }
                    if (result != null) return@coroutineScope result
                    pending.remove(task)
                }
                null
            } finally {
                fallback.forEach { it.cancel() }
            }
        }
    }

    private fun homeResponse(card: VideoCard): SearchResponse =
        newMovieSearchResponse(card.title, card.url, TvType.NSFW) {
            val local = homePosters.cached(card)
            val poster = local ?: homePosters.displayUrl(card)
            posterUrl = poster
            posterHeaders = if (local != null) emptyMap() else Network.imageHeaders(poster, referer(card.url))
        }

    private suspend fun reviewHomeCards(cards: List<VideoCard>, budget: Long): List<VideoCard> = coroutineScope {
        if (cards.isEmpty()) return@coroutineScope cards
        val batch = cards.take(10).map { card ->
            async {
                val page = RequestLimits.optional(budget) {
                    homeDetailPermits.withPermit { document(PageRequest(card.url, allowNotFound = true)) }
                } ?: return@async card to false
                if (page.attr("data-response-code") in setOf("404", "410")) return@async null
                val detail = Metadata.detail(page, spec)
                if (detail.title.isBlank()) return@async card to false
                val tags = (card.tags + detail.tags).distinct()
                card.copy(title = detail.title, poster = card.poster ?: detail.poster, tags = tags) to true
            }
        }.awaitAll().filterNotNull()
        // Prioritize reviewed cards while keeping cards whose detail pages timed out.
        val (reviewed, unchecked) = batch.partition { it.second }
        (reviewed + unchecked).map { it.first } + cards.drop(10)
    }

    private suspend fun homeCards(category: String, page: Int): List<VideoCard> =
        if (category == homemade) groupedHomeCards(category, page) else homeCategoryCards(category, page).shuffled()

    private suspend fun groupedHomeCards(category: String, page: Int, home: Boolean = true): List<VideoCard> = coroutineScope {
        val sections = category.split('/')
        val feeds = sections.map { term ->
            async {
                RequestLimits.optional(if (home) 3500 else 6500) {
                    if (home) homeCategoryCards(term, page) else categoryCards(term, page)
                }
            }
        }.awaitAll()
        if (feeds.all { it == null }) throw ErrorLoadingException("Noodle Magazine: каталог не ответил для раздела «$category»")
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
        val cards = if (category == homemade) groupedHomeCards(category, page, home = false) else categoryCards(category, page)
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
    override suspend fun posterPage(url: String): Document = document(PageRequest(url))

    override suspend fun searchMetadata(url: String): VideoDetail = Metadata.detail(document(PageRequest(url)), spec)
    override suspend fun fullTitle(url:String):String? = searchMetadata(url).title
    override suspend fun load(url:String):LoadResponse {
        val page=document(PageRequest(url));val detail=Metadata.detail(page,spec)
        rememberNoodlePosters(url, page)
        if(detail.title.isBlank())throw ErrorLoadingException("Video title is missing")
        val relatedBlock = page.selectFirst("#list_videos_related_videos_items") ?: page.selectFirst("#list_videos")
        var related = NoodleCatalogue.distinct(
            relatedBlock?.let { Metadata.cards(it, spec.copy(cards = "div.item")).map(::response) }.orEmpty(), url,
        )
        if (related.size < RECOMMENDATION_LIMIT * 3) {
            val terms = detail.tags.distinctBy(String::lowercase).take(3)
                .ifEmpty { listOf(detail.title).filter { it.count(Char::isLetter) >= 8 } }
            related = coroutineScope {
                val matches = terms.map { term -> async { RequestLimits.optional(1300) { results(term, 1) }.orEmpty() } }
                    .awaitAll().flatten()
                NoodleCatalogue.distinct(related + matches, url).take(RECOMMENDATION_LIMIT * 3)
            }
        }
        return newMovieLoadResponse(detail.title,url,TvType.NSFW,url){
            posterUrl=detail.poster;posterHeaders=Network.headers(referer(url));tags=detail.tags;recommendations=related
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

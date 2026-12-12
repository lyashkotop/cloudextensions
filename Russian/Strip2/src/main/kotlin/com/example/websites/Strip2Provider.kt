package com.example.websites

import com.cloudextensions.russian.ContentPolicy
import com.cloudextensions.russian.Metadata
import com.cloudextensions.russian.Network
import com.cloudextensions.russian.PageRequest
import com.cloudextensions.russian.Playback
import com.cloudextensions.russian.PosterSource
import com.cloudextensions.russian.QualityLinks
import com.cloudextensions.russian.RequestLimits
import com.cloudextensions.russian.RussianProvider
import com.cloudextensions.russian.Section
import com.cloudextensions.russian.SiteSpec
import com.cloudextensions.russian.Strip2Posters
import com.cloudextensions.russian.VideoDetail
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

private const val RELATED_TIMEOUT_MS = 2_000L
private const val HOME_TIMEOUT_MS = 10_000L
private const val RELATED_TAGS = 3
private const val RELATED_PAGE_MS = 1_250L
private const val RELATED_CARD_LIMIT = 16
private const val IDENTITY_SEGMENTS = 3

class Strip2Provider :
    RussianProvider(
        SiteSpec(
            id = "Strip2",
            title = "Strip2",
            origin = "https://vps402.strip2.co",
            cards = ".tiled_item",
            link = "a[href*=/video/]",
            titleSelector = ".tile_descr_2l",
            searchMode = "post",
            tagSelector = "[itemprop=tag], .info-table [itemprop=genre]",
            descriptionSelector = ".file-card__description",
            related = ".tiles_wrapper",
            sections =
                listOf(
                    Section("Новинки", "/"),
                    Section("Неделя", "/videocat/most-popular/"),
                    Section("Месяц", "/videocat/mobile/"),
                    Section("ТОП", "/videocat/top-rated/"),
                    Section("Альтушки", "/videocat/tag/altuwki/"),
                    Section("Секс на вписке", "/videocat/tag/seks-na-vpiske/"),
                    Section("Русское частное", "/videocat/tag/russkoe-chastnoe/"),
                    Section("Мама и сын", "/videocat/tag/mama-i-syn/"),
                    Section("Казашки", "/videocat/tag/kazawki/"),
                    Section("Чеченки", "/videocat/tag/chechenki/"),
                    Section("Теща", "/videocat/tag/tescha/"),
                    Section("Ебут жену", "/videocat/tag/ebut-zhenu/"),
                    Section("Сексвайф", "/videocat/tag/seksvajf/"),
                    Section("Русские мамки", "/videocat/tag/russkie-mamki/"),
                    Section("Юные девушки 18+", "/videocat/tag/junye-devuwki-18/"),
                    Section("Подростки 18+", "/videocat/tag/podrostki-18/"),
                    Section("Alina Rai", "/videocat/tag/alina-rai/"),
                    Section("Александр Пистолетов", "/videocat/tag/aleksandr-pistoletov/"),
                    Section("Desert Angel", "/videocat/tag/desert-angel/"),
                    Section("Ava Addams", "/videocat/tag/ava-addams/"),
                    Section("Danny D", "/videocat/tag/danny-d/"),
                    Section("Елена Беркова", "/videocat/tag/elena-berkova/"),
                    Section("Jeny Smith", "/videocat/tag/jeny-smith/"),
                    Section("Brianna Beach", "/videocat/tag/brianna-beach/"),
                    Section("Mia Khalifa", "/videocat/tag/mia-khalifa/"),
                    Section("Kendra Lust", "/videocat/tag/kendra-lust/"),
                    Section("Gina Gerson", "/videocat/tag/gina-gerson/"),
                    Section("Rocco Siffredi", "/videocat/tag/rocco-siffredi/"),
                ),
        )
    ),
    PosterSource {
    override val reuseConfirmedPosters = true
    override val requiresListingReview = true
    override val relatedBudgetMillis = RELATED_TIMEOUT_MS

    private val dimensions = Regex("""(\d+)\s*[×x]\s*(\d+)""")

    override fun readMetadata(document: Document): VideoDetail {
        val detail = super.readMetadata(document)
        val poster = Strip2Posters.published(document).firstOrNull() ?: detail.poster
        return detail.copy(poster = poster)
    }

    override suspend fun resolvePoster(
        url: String,
        poster: String?,
        headers: Map<String, String>,
    ): String? = Strip2Posters.resolve(url, poster, headers)

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        // CloudStream requests all rows together. A failed category should not cancel the home
        // page.
        val row = RequestLimits.optional(HOME_TIMEOUT_MS) { super.getMainPage(page, request) }
        return row?.takeIf { it.items.any { section -> section.list.isNotEmpty() } }
            ?: newHomePageResponse(emptyList(), false)
    }

    override suspend fun related(
        document: Document,
        detail: VideoDetail,
        url: String,
    ): List<SearchResponse> {
        val native =
            document.select(spec.related).flatMap { Metadata.cards(it, spec) }.map(::response)
        val address = document.baseUri().toHttpUrlOrNull() ?: return native
        val categories =
            document
                .select(".info-table a[href*=/videocat/], a[itemprop=tag][href*=/videocat/]")
                .asSequence()
                .filter { ContentPolicy.accepts(it.text(), source = spec.id) }
                .mapNotNull { address.resolve(it.attr("href")) }
                .filter {
                    it.host == address.host &&
                        it.encodedPath.startsWith("/videocat/") &&
                        it.encodedPath.trimEnd('/') != "/videocat/categories"
                }
                .distinct()
                .take(RELATED_TAGS)
                .toList()
        val relatedCategories = coroutineScope {
            categories
                .map { category ->
                    async {
                        RequestLimits.optional(RELATED_PAGE_MS) {
                                val listing =
                                    Network.cataloguePage(PageRequest(category.toString()), url)
                                val actual = listing.baseUri().toHttpUrlOrNull()
                                if (
                                    actual?.host != category.host ||
                                        actual.encodedPath.trimEnd('/') !=
                                            category.encodedPath.trimEnd('/')
                                ) {
                                    return@optional emptyList()
                                }
                                Metadata.cards(listing, spec)
                                    .take(RELATED_CARD_LIMIT)
                                    .map(::response)
                            }
                            .orEmpty()
                    }
                }
                .awaitAll()
                .flatten()
        }
        return (native + relatedCategories)
            .filterNot {
                Metadata.catalogueKey(spec.id, it.url) == Metadata.catalogueKey(spec.id, url)
            }
            .distinctBy { Metadata.catalogueKey(spec.id, it.url) }
    }

    fun downloadableSources(document: Document): List<Playback.Source> =
        downloadSources(document, limitQuality = true)

    private fun downloadSources(document: Document, limitQuality: Boolean): List<Playback.Source> {
        val address = document.baseUri().toHttpUrlOrNull() ?: return emptyList()
        return document
            .select("a[href*=/video/download/]")
            .mapNotNull { link ->
                val url = address.resolve(link.attr("href")) ?: return@mapNotNull null
                if (
                    url.host != address.host ||
                        !url.encodedPath.startsWith("/video/download/") ||
                        !url.encodedPath.endsWith(".mp4", true)
                )
                    return@mapNotNull null
                val size = dimensions.find(link.text())
                val width = size?.groupValues?.get(1)?.toIntOrNull()
                val height = size?.groupValues?.get(2)?.toIntOrNull()
                val shortSide = if (width != null && height != null) minOf(width, height) else null
                if (limitQuality && shortSide != null && !QualityLinks.allowed(shortSide))
                    return@mapNotNull null
                Playback.Source(url.toString(), shortSide?.let { "${it}p" })
            }
            .distinctBy { it.url }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val document = page(PageRequest(data))
        val downloads = downloadableSources(document)
        val actual = document.baseUri().toHttpUrlOrNull()
        val direct =
            document
                .selectFirst(".file-card link[itemprop=contentUrl][href]")
                ?.absUrl("href")
                ?.toHttpUrlOrNull()
                ?.takeIf { it.isHttps && it.encodedPath.endsWith(".mp4", true) }
                ?.takeIf { media ->
                    actual?.pathSegments?.getOrNull(1) != null &&
                        actual.pathSegments[1] in media.pathSegments
                }
                ?.let { media ->
                    val identity = media.pathSegments.dropLast(1).takeLast(IDENTITY_SEGMENTS)
                    val matching =
                        downloadSources(document, limitQuality = false).firstOrNull {
                            it.url
                                .toHttpUrlOrNull()
                                ?.pathSegments
                                ?.dropLast(1)
                                ?.takeLast(IDENTITY_SEGMENTS) == identity
                        }
                    val quality = matching?.label?.removeSuffix("p")?.toIntOrNull()
                    if (quality != null && !QualityLinks.allowed(quality)) null
                    else Playback.Source(media.toString(), matching?.label)
                }
        return Playback.linksFromPage(
            name,
            mainUrl,
            document.baseUri(),
            document,
            downloads + listOfNotNull(direct),
            subtitleCallback,
            callback,
        )
    }
}

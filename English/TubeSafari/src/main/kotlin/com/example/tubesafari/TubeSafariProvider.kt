package com.example.tubesafari

import com.cloudextensions.russian.ContentPolicy
import com.cloudextensions.russian.DetailEnrichment
import com.cloudextensions.russian.Metadata
import com.cloudextensions.russian.PageRequest
import com.cloudextensions.russian.Playback
import com.cloudextensions.russian.PosterSource
import com.cloudextensions.russian.RequestLimits
import com.cloudextensions.russian.RussianProvider
import com.cloudextensions.russian.Section
import com.cloudextensions.russian.SiteSpec
import com.cloudextensions.russian.TubeSafariPosters
import com.cloudextensions.russian.VideoDetail
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.jsoup.nodes.Document

private const val POSTER_TIMEOUT_MS = 5600L
private const val VERIFY_MS = 3_500L
private const val SOURCES_MS = 4_000L

class TubeSafariProvider :
    RussianProvider(
        SiteSpec(
            id = "TubeSafari",
            title = "TubeSafari",
            origin = "https://tubesafari.com",
            cards = ".vid_li:has(a[href*=/video]), .vid_li:has(a[href*=/watch/])",
            link = "a[href*=/video],a[href*=/watch/]",
            titleSelector = ".vid_title,.video_title",
            related = ".video_list:has(.vid_li)",
            searchMode = "get",
            tagSelector = ".video_tags a, .video_info a[href*=/search/], .tags a",
            descriptionSelector = ".video_description, .video_description p",
            sections =
                listOf(
                    Section("Swallow", "/search/swallow"),
                    Section("Fetish", "/search/fetish"),
                    Section("Shower", "/search/shower"),
                    Section("Pov", "/search/pov"),
                    Section("Party", "/search/party"),
                    Section("Lesbian", "/search/lesbian"),
                    Section("Amateur Anal", "/search/amateur-anal"),
                    Section("Asian Anal", "/search/asian-anal"),
                    Section("Latex", "/search/latex"),
                    Section("Ass Licking", "/search/ass-licking"),
                    Section("Japanese", "/search/japanese"),
                    Section("Best Blowjob", "/search/best-blowjob"),
                    Section("Squirting", "/search/squirting"),
                    Section("Bts", "/search/bts"),
                    Section("Bdsm", "/search/bdsm"),
                    Section("Throat Fuck", "/search/throat-fuck"),
                    Section("Amateur Couple", "/search/amateur-couple"),
                    Section("Casting", "/search/casting"),
                    Section("Natural", "/search/natural"),
                    Section("Milf", "/search/milf"),
                    Section("Cumshot", "/search/cumshot"),
                    Section("Edging", "/search/edging"),
                    Section("Cfnm", "/search/cfnm"),
                    Section("Fisting", "/search/fisting"),
                    Section("Missionary", "/search/missionary"),
                    Section("Solo Girl", "/search/solo-girl"),
                    Section("Curvy", "/search/curvy"),
                    Section("Femdom Pegging", "/search/femdom-pegging"),
                    Section("Dirty Talk", "/search/dirty-talk"),
                    Section("Interracial", "/search/interracial"),
                    Section("Amateur Milf", "/search/amateur-milf"),
                    Section("Massage", "/search/massage"),
                    Section("4K", "/search/4k"),
                    Section("Real Homemade", "/search/real-homemade"),
                    Section("British", "/search/british"),
                    Section("Face Fuck", "/search/face-fuck"),
                    Section("Facesitting", "/search/facesitting"),
                    Section("Big Cock", "/search/big-cock"),
                    Section("Sex", "/search/sex"),
                    Section("Panties", "/search/panties"),
                    Section("Pinay", "/search/pinay"),
                    Section("Czech", "/search/czech"),
                    Section("Pornstar", "/search/pornstar"),
                    Section("Parody", "/search/parody"),
                    Section("Blonde", "/search/blonde"),
                    Section("Real Orgasm", "/search/real-orgasm"),
                    Section("Latina", "/search/latina"),
                    Section("Mexicana", "/search/mexicana"),
                    Section("German", "/search/german"),
                    Section("Ass Eating", "/search/ass-eating"),
                    Section("Kink", "/search/kink"),
                    Section("Cuckold", "/search/cuckold"),
                    Section("Anal Creampie", "/search/anal-creampie"),
                    Section("Orgasm", "/search/orgasm"),
                    Section("Pov Blowjob", "/search/pov-blowjob"),
                    Section("Bukkake", "/search/bukkake"),
                    Section("Big Tits", "/search/big-tits"),
                    Section("Creampie", "/search/creampie"),
                    Section("Big Booty", "/search/big-booty"),
                    Section("Gangbang", "/search/gangbang"),
                    Section("Cum In Mouth", "/search/cum-in-mouth"),
                    Section("Sloppy Blowjob", "/search/sloppy-blowjob"),
                    Section("Huge Tits", "/search/huge-tits"),
                    Section("Reaction", "/search/reaction"),
                    Section("Riding Dick", "/search/riding-dick"),
                    Section("Pussy Eating", "/search/pussy-eating"),
                    Section("Dildo", "/search/dildo"),
                    Section("Cum Swallowing", "/search/cum-swallowing"),
                    Section("Mature", "/search/mature"),
                    Section("Facial", "/search/facial"),
                    Section("Femdom Handjob", "/search/femdom-handjob"),
                    Section("Orgy", "/search/orgy"),
                    Section("Solo Squirt", "/search/solo-squirt"),
                    Section("Threesome", "/search/threesome"),
                    Section("Squirt", "/search/squirt"),
                    Section("Big Ass", "/search/big-ass"),
                    Section("Chubby", "/search/chubby"),
                    Section("Amador", "/search/amador"),
                    Section("Arab", "/search/arab"),
                    Section("Riding", "/search/riding"),
                    Section("Cum On Face", "/search/cum-on-face"),
                    Section("Deepthroat", "/search/deepthroat"),
                    Section("Russian", "/search/russian"),
                    Section("Italian", "/search/italian"),
                ),
        )
    ),
    PosterSource {
    override var lang = "en"
    override val posterTimeoutMs = POSTER_TIMEOUT_MS
    override val requiresListingReview = true

    override suspend fun searchRequest(term: String): PageRequest =
        PageRequest(
            mainUrl
                .toHttpUrl()
                .newBuilder()
                .encodedPath("/search/")
                .addPathSegment(Metadata.clean(term).replace(' ', '-'))
                .build()
                .toString()
        )

    override suspend fun enrichMetadata(document: Document, detail: VideoDetail): VideoDetail =
        verifyOriginal(document, detail, budget = 3_500, allowUnverified = true)

    override suspend fun reviewMetadata(document: Document, detail: VideoDetail): VideoDetail =
        verifyOriginal(document, detail, budget = 2_500)

    override suspend fun reviewHomeMetadata(document: Document, detail: VideoDetail): VideoDetail =
        verifyOriginal(document, detail, budget = 800, allowUnverified = true)

    private suspend fun verifyOriginal(
        document: Document,
        detail: VideoDetail,
        budget: Long,
        allowUnverified: Boolean = false,
    ): VideoDetail {
        val partner =
            PartnerVideo.from(document)
                ?: return DetailEnrichment.verifyOriginal(
                    document,
                    spec,
                    detail,
                    budget,
                    allowUnverified,
                )
        if (DetailEnrichment.isUnavailable(document))
            throw ErrorLoadingException("Видео удалено или недоступно")
        val source =
            RequestLimits.optional(budget) {
                    try {
                        Result.success(partner.metadata())
                    } catch (error: ErrorLoadingException) {
                        Result.failure(error)
                    }
                }
                ?.getOrThrow()
        if (source == null) {
            if (allowUnverified) return detail
            throw ErrorLoadingException("Не удалось проверить оригинал")
        }
        if (!ContentPolicy.accepts(source.title, source.tags, source.description, spec.id)) {
            throw ErrorLoadingException("Видео скрыто фильтром категорий")
        }
        return DetailEnrichment.merge(detail, source)
            .copy(tags = (detail.tags + source.tags).distinctBy(String::lowercase))
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val document = page(PageRequest(data))
        val partner = PartnerVideo.from(document)
        if (partner != null) {
            verifyOriginal(document, readMetadata(document), VERIFY_MS)
            val streams = RequestLimits.optional(SOURCES_MS) { partner.sources() }.orEmpty()
            if (
                streams.isNotEmpty() &&
                    Playback.linksFromPage(
                        name,
                        mainUrl,
                        data,
                        Document.createShell(partner.playerUrl),
                        streams,
                        subtitleCallback,
                        callback,
                        useResolvedUrl = true,
                    )
            )
                return true
        }
        return Playback.linksFromPage(
            name,
            mainUrl,
            data,
            document,
            emptyList(),
            subtitleCallback,
            callback,
        )
    }

    override fun readMetadata(document: Document): VideoDetail {
        val detail = super.readMetadata(document)
        if (detail.title.isNotBlank() || document.selectFirst("iframe#video2") == null)
            return detail
        val title = document.title().replace(Regex("(?i)\\s+-\\s+tubesafari\\.com$"), "")
        return detail.copy(
            title = Metadata.title(document.baseUri(), listOf(title), fromDetail = true)
        )
    }

    override suspend fun resolvePoster(
        url: String,
        poster: String?,
        headers: Map<String, String>,
    ): String? = TubeSafariPosters.resolve(url, poster, headers)
}

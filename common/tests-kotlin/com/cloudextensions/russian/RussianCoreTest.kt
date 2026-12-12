package com.cloudextensions.russian

import java.io.File
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.Jsoup

private const val SMALL_ID = 999L
private const val GROUPED_ID = 1_234_567L
private const val SUGGESTION_COUNT = 46
private const val HEAVY_PAGE_SIZE = 24
private const val ROTATION_START = 3
private const val ROTATION_END = 26
private const val NEW_LIST_START = 23
private const val NEW_LIST_END = 50
private const val TWO_SECONDS_MS = 2000L
private const val LOW_RES = 400
private const val HD = 720
private const val QHD = 1440
private const val UHD = 2160
private const val FULL_HD = 1080
private const val UNIQUE_ALIASES = 3
private const val TRAILER: Byte = 7
private const val PARTNER_PREFIX: Byte = 7
private const val FIRST_PREFIX: Byte = 3
private const val MIRROR_PREFIX: Byte = 4
private const val DIFFERENT_PREFIX: Byte = 5
private const val TITLE_REPEATS = 3
private const val TITLE_PREFIX = 127
private const val TRUNCATED_TITLE = 64
private const val LONG_PAGE_COUNT = 120
private const val GRID_PAGE_COUNT = 24
private const val TIME_LIMIT_NS = 2_000_000_000L
private const val TIMEOUT_MS = 30L
private const val SLOW_REQUEST_MS = 3000L

private var checks = 0

private fun verify(value: Boolean, message: String) {
    checks++
    check(value) { message }
}

fun main(args: Array<String>) {
    verify(KvsUrls.videoBucket(SMALL_ID) == "0/0", "KVS initial directory")
    verify(KvsUrls.videoBucket(GROUPED_ID) == "1000000/1234000", "KVS directory grouping")
    val fixture = parseSiteSpec("fixture", "title=\"Old\", cards =\n \".one,\" +\n \".two\"")
    verify(
        fixture.title == "Old" && fixture.cards == ".one,.two",
        "compact and formatted site fields",
    )
    testSearchPaging()
    testSparseProviderFillsFromNextSourcePage()
    testStrictSearchSkipsUnverifiedCards()
    testHomeCategoriesAndFirstPage()
    testSearchPageWindow()
    testSmallSearchCache()
    testCategoryWithoutSearchResults()
    testRecommendations()
    ListingChecks.run()
    PlaybackChecks.run()
    AggregatorChecks.run()
    MetadataChecks.run()
    PageChecks.run()
    PolicyChecks.run()
    if (args.size == 2 && args[0] == "--live-dir") {
        live(File(args[1]))
        searchLive(File(args[1]))
    }
    // The standalone test process can exit once all checks finish, even while HTTP workers are
    // idle.
    kotlin.system.exitProcess(0)
}

private val hcSpec =
    SiteSpec("HcBDSMX", "hcBDSM", "https://hcbdsm.com", ".clip", "a", "h3", emptyList())

private val spec =
    SiteSpec(
        "Test",
        "Test",
        "https://example.org",
        ".card",
        "a[href]",
        ".title",
        listOf(Section("Latest", "/")),
    )

private val listing =
    Jsoup.parse(
        """<div class=card><a href='/video/1/' title='A complete original title'><img """ +
            """src='data:image/gif;base64,x' data-original='/poster.jpg'><span class=title>A """ +
            """complete…</span></a><span class=duration>02:03</span></div><div class=card><a href='/""" +
            """video/1/' title='duplicate'>duplicate</a></div><div class=card><a href='/video/2/' """ +
            """title='gay'>blocked</a></div>""",
        "https://example.org/",
    )

private val seoSpec =
    SiteSpec("probe", "Probe", "https://example.org", ".card", "a", "h3", emptyList())

private val nextPage =
    Jsoup.parse(
        """<h1>Actual video</h1><script id=__NEXT_DATA__ type=application/json>""" +
            """{"props":{"pageProps":{"firstVideo":{"basePath":"/video/""" +
            """123","metadata":{"duration":"PT23S","description":"Watch advertising on """ +
            """Site."},"tags":[{"name":"Bondage"}],"sources":[{"src":"https://cdn.example.org/""" +
            """123.mp4"}]}}}}</script>""",
        "https://example.org/video/123",
    )

private val aggSpec =
    SiteSpec("TubeBDSM", "Tube", "https://example.org", ".none", "a", ".title", emptyList())

private val aliasSpec = aggSpec.copy(cards = ".card")

private object ListingChecks {
    fun run() {
        verifySearchGrid()
        verifySourceFilters()
        verifySiteTags()
        verifyEmptyResults()
        verifyRotatedResults()
        verifyDuplicateKeys()
        verifyEmbeddedPlayers()
    }

    private fun verifySearchGrid() {
        val bdsmSearchShell =
            """<div class="search-page"><div class="videos-page" id="found"></div>
        <div class="recommendations"><div class="videos-page"></div></div>
        <div class="videos-page trending"></div></div>"""
        verify(
            SearchListingEvidence.bdsmPornSearchGrid(Jsoup.parse(bdsmSearchShell))?.id() ==
                "found" &&
                SearchListingEvidence.bdsmPornSearchGrid(
                    Jsoup.parse(
                        bdsmSearchShell.replace(
                            """<div class="videos-page" id="found"></div>""",
                            "",
                        )
                    )
                ) == null,
            "BDSM-Porn only accepts the result grid and skips recommendations and trends",
        )
        testCardOpensFromRunningPrefetch()
        val partnerSpec =
            SiteSpec(
                "TubeBDSM",
                "Aggregator",
                "https://example.org",
                ".card",
                "a",
                ".title",
                emptyList(),
            )
        val partnerHtml =
            Jsoup.parse(
                """
        <h1>Current video</h1><div id=extras><a rel=tag>Portraits</a></div>
        <div id=singlePostSimilarVids><div class="item clip"><div class=thumb style="background-image:url('/cover.jpg')"></div>
        <a class=clip-link title="Related video" href="/ru/related">Related video</a></div></div>
    """,
                "https://anal.media/ru/current",
            )
        verify(
            AggregatorPages.detail(partnerHtml, partnerSpec).tags == listOf("Portraits") &&
                AggregatorPages.related(partnerHtml, partnerSpec).single().poster ==
                    "https://anal.media/cover.jpg",
            "TubeBDSM reads the partner's real tag and styled recommendation image",
        )
        val partnerJson =
            Jsoup.parse(
                """
        <script>var video_related = [{"u":"/video.match/example","tf":"Related video","i":"https://example.org/cover.jpg"},
        {"u":"https://other.example/video.ad/example","tf":"Advert"}];</script>
    """,
                "https://www.xv-ru.com/video.current/example",
            )
        verify(
            AggregatorPages.related(partnerJson, partnerSpec).single().url ==
                "https://www.xv-ru.com/video.match/example",
            "TubeBDSM accepts the declared video recommendation and excludes other hosts",
        )
    }

    private fun verifySourceFilters() {
        verify(
            !ContentPolicy.accepts("Example SCAT video") &&
                !ContentPolicy.accepts("Example video", listOf("scat")) &&
                ContentPolicy.accepts("Scattered clouds"),
            "scat matches a complete word in titles and tags",
        )
        verify(
            ContentPolicy.accepts("High-heels in the title") &&
                !ContentPolicy.accepts("Example video", listOf("high-heels")) &&
                !ContentPolicy.accepts("Example video", listOf("High Heels")),
            "high-heels is blocked in tags only",
        )
        verify(
            !ContentPolicy.accepts("Example video", listOf("Дрочка  члена"), source = "Strip2") &&
                !ContentPolicy.accepts("Example video", listOf("дрока члена"), source = "Strip2") &&
                ContentPolicy.accepts("Дрочка члена", source = "Strip2") &&
                ContentPolicy.accepts("Example video", listOf("дрочка члена"), source = "ThisVid"),
            "Strip2 blocks both spellings in tags only",
        )
        verifyExactTags()
    }

    private fun verifyExactTags() {
        verify(
            !ContentPolicy.accepts("A video", listOf("PEE")) &&
                ContentPolicy.accepts("Pee in a title", listOf("peeking")),
            "pee matches only complete words in tags",
        )
        verify(
            !ContentPolicy.accepts("A video", listOf("PornStar"), source = "EPorner") &&
                ContentPolicy.accepts("Pornstar", source = "EPorner") &&
                ContentPolicy.accepts("A video", listOf("Pornstar"), source = "TubeSafari"),
            "pornstar is an EPorner tag rule",
        )
        verify(
            ContentPolicy.accepts("A video", listOf("Видео  HD"), source = "XHamster") &&
                !ContentPolicy.accepts("A video", listOf("Видео HD", "scat"), source = "XHamster"),
            "xHamster allows HD while keeping the general tag filter",
        )
        verify(
            !ContentPolicy.accepts("A sample", listOf("PIERCED-COCK")) &&
                ContentPolicy.accepts("Pierced cock in a title"),
            "pierced cock is blocked in tags only",
        )
        verify(
            !ContentPolicy.accepts("Example", listOf("#FAT"), source = "HurtSex") &&
                ContentPolicy.accepts("Fat", listOf("fatty"), source = "HurtSex") &&
                ContentPolicy.accepts("Example", listOf("fat"), source = "Xnxx"),
            "HurtSex blocks the exact fat tag",
        )
        verify(
            !ContentPolicy.accepts("Example", listOf("#Prolapse"), source = "SickR") &&
                ContentPolicy.accepts("Prolapse", listOf("other"), source = "SickR") &&
                ContentPolicy.accepts("Example", listOf("prolapse"), source = "SickJunk"),
            "SickR blocks the exact prolapse tag only",
        )
    }

    private fun verifySiteTags() {
        verify(
            !ContentPolicy.accepts("Wanking", source = "BDSMStreak") &&
                !ContentPolicy.accepts("Example", listOf("Wanking"), source = "BDSMStreak") &&
                !ContentPolicy.accepts(
                    "Example",
                    description = "A wanking example",
                    source = "BDSMStreak",
                ) &&
                ContentPolicy.accepts("Wanking", listOf("wanking"), source = "HurtSex"),
            "BDSM Streak blocks wanking in search and detail text",
        )
        verify(
            !ContentPolicy.accepts("Sample", listOf("#Gags"), source = "BoundHub") &&
                ContentPolicy.accepts("Gags", source = "BoundHub") &&
                ContentPolicy.accepts("Sample", listOf("Gags"), source = "TubeSafari"),
            "BoundHub gags block applies only to its tags",
        )
        for (tag in listOf("#CBT", "#femdom", "#cbtfemdom")) {
            verify(
                !ContentPolicy.accepts("Lesbians", listOf(tag), source = "BDSMStreak"),
                "BDSMStreak rejects the explicitly blocked tag $tag before exceptions",
            )
        }
        verify(
            !ContentPolicy.accepts("A sample", listOf("#Femdom"), source = "BDSMX") &&
                ContentPolicy.accepts("Femdom in the title", source = "BDSMX") &&
                ContentPolicy.accepts("A sample", listOf("femdom"), source = "DarknessPorn"),
            "BDSMX femdom block is scoped to its tags",
        )
    }

    private fun verifyEmptyResults() {
        val realThumbs = JSONArray().put(JSONObject().put("id", "match"))
        val coco = "https://ru.xhamster.com/search/Coco".toHttpUrl()
        verify(
            SearchListingEvidence.xHamsterSearchRoute(
                coco,
                "https://ru.xhamster.com/search/coco/".toHttpUrl(),
            ) &&
                !SearchListingEvidence.xHamsterSearchRoute(
                    coco,
                    "https://ru.xhamster.com/search/popular".toHttpUrl(),
                ) &&
                !SearchListingEvidence.xHamsterSearchRoute(
                    coco,
                    "https://example.com/search/coco".toHttpUrl(),
                ),
            "xHamster accepts the canonical spelling of the same search term",
        )
        val suggestionsOnly =
            JSONObject()
                .put("searchScope", "video")
                .put(
                    "entity",
                    JSONObject().put("queryOrig", "egshjsndvedjdjjsnxnd").put("total", 0),
                )
                .put("searchResult", JSONObject().put("videoThumbProps", realThumbs))
                .put(
                    "searchTitleSummaryComponent",
                    JSONObject().put("resultCount", "46 результатов"),
                )
        verify(
            SearchListingEvidence.xHamsterResults(suggestionsOnly, "egshjsndvedjdjjsnxnd", "200") ==
                null,
            "xHamster discards fallback cards and the page counter when the search entity has no matches",
        )
        suggestionsOnly
            .getJSONObject("entity")
            .put("queryOrig", "coco")
            .put("total", SUGGESTION_COUNT)
        verify(
            SearchListingEvidence.xHamsterResults(suggestionsOnly, "Coco", "200")?.length() == 1,
            "xHamster retains the real result grid when the source reports a match",
        )
        verify(
            SearchListingEvidence.xHamsterResults(suggestionsOnly, "egshjsndvedjdjjsnxnd", "200") ==
                null,
            "xHamster rejects a result grid identifying a different query",
        )
        val nonsense = "https://ru.xhamster.com/search/evndjdhdhdhb".toHttpUrl()
        verify(
            SearchListingEvidence.xHamsterSearchRoute(nonsense, nonsense) &&
                SearchListingEvidence.xHamsterResults(suggestionsOnly, "coco", "404") == null,
            "xHamster rejects fallback cards on a 404 at the requested search address",
        )
        val mobileCategory =
            JSONObject(
                """{"channelInfo":{"slug":"homemade","type":"video"},
        "layoutPage":{"trendingVideoListProps":{"videoThumbProps":[{"id":7}]}}}"""
            )
        verify(
            SearchListingEvidence.xHamsterCategoryResults(mobileCategory, "homemade")?.length() ==
                1 &&
                SearchListingEvidence.xHamsterCategoryResults(mobileCategory, "vintage") == null,
            "xHamster reads only the matching mobile category grid",
        )
    }

    private fun verifyRotatedResults() {
        val heavyLatest = (1..HEAVY_PAGE_SIZE).map(Int::toString).toSet()
        val heavyRotated = (ROTATION_START..ROTATION_END).reversed().map(Int::toString).toSet()
        verify(
            SearchListingEvidence.heavyRIsFallback(heavyRotated, heavyLatest) &&
                !SearchListingEvidence.heavyRIsFallback(
                    (NEW_LIST_START..NEW_LIST_END).map(Int::toString).toSet(),
                    heavyLatest,
                ),
            "HeavyR rejects a rotated no-match grid and preserves a distinct search result set",
        )
        verify(
            !SearchListingEvidence.matchesTitle("Latest upload", "zzqnomatch928") &&
                SearchListingEvidence.matchesTitle("A match with a hyphen", "with-a-hyphen"),
            "HeavyR checks all title words when an unpaginated grid is ambiguous",
        )
        for (encoded in
            listOf(
                "0157e0a7f8a2d5f80bed5faff0",
                "024f7dd1e4fb9d4315a494f00b",
                "073595aa60711b77d27926347c",
                "059c27f8b6659ca81889344976",
            )) verify(
            PlayerUrls.decode(encoded) == "https://",
            "real player URL prefix matches the source JavaScript decoder",
        )
        verify(
            EmbeddedPlayers.decodeAb("L2dldF9maWxlLzЕvdmlkZW8ubXА0") == "/get_file/1/video.mp4",
            "public player alphabet preserves the real media path",
        )
        verify(
            EmbeddedPlayers.decodeAb("garbage") == null,
            "invalid encoded strings never become media URLs",
        )
    }

    private fun verifyDuplicateKeys() {
        val hcReuploads =
            Jsoup.parse(
                """
        <a class=clip href="/video/201/"><h3>An Original Sample Title</h3><span>06:42</span><img src="https://v3.bdsmstreak.com/media/videos/tmb/123/default.jpg"></a>
        <a class=clip href="/video/202/"><h3>An Original - Sample Title!</h3><span>06:42</span></a>
        <a class=clip href="/video/203/"><h3>An Original Sample Title</h3><span>06:43</span></a>
        <a class=clip href="/video/204/"><h3>A Retitled Sample</h3><img src="https://v3.bdsmstreak.com/media/videos/tmb/123/1.jpg?size=320"></a>
        """,
                "https://hcbdsm.com/latest-updates/",
            )
        verify(
            Metadata.cards(hcReuploads, hcSpec).map { it.url } ==
                listOf("https://hcbdsm.com/video/201/", "https://hcbdsm.com/video/203/"),
            "hcBDSM removes reuploads by normalized title and exact duration or original poster ID",
        )
        verify(
            Metadata.catalogueKey("HcBDSMX", "https://hcbdsm.com/video/202/alias") ==
                Metadata.catalogueKey("HcBDSMX", "https://hcbdsm.com/video/201/"),
            "hcBDSM retains the reupload identity across URL aliases",
        )
        val pervertiumAliases =
            Jsoup.parse(
                "<a class=card href='/videos/123/old/?ref=feed' title='First Video'></a>" +
                    "<a class=card href='https://pervertium.com/videos/123/new/' title='Duplicate Video'></a>" +
                    "<a class=card href='/videos/124/video/' title='Distinct Video'></a>",
                "https://www.pervertium.com/",
            )
        val pervertium =
            SiteSpec(
                "Pervertium",
                "Pervertium",
                pervertiumAliases.baseUri(),
                ".card",
                "a",
                ".title",
                emptyList(),
            )
        verify(
            Metadata.cards(pervertiumAliases, pervertium).map { it.title } ==
                listOf("First Video", "Distinct Video"),
            "Pervertium aliases collapse while distinct video IDs remain",
        )
    }

    private fun verifyEmbeddedPlayers() {
        val embedPage =
            Jsoup.parse(
                """<script>window.initials={"sharingComponent":{"shareLink":"https://xhamster.com/videos/""" +
                    """source-123"},"xplayerSettings":{"sources":{"hls":{"h264":{""" +
                    """"url":"encrypted-value"}},"standard":{"h264":[{"url":"https://cdn.example.org/""" +
                    """source.mp4","quality":"720p"}]}}}};</script>""",
                "https://xhamster.com/embed/123",
            )
        verify(
            EmbeddedPlayers.original(embedPage) == "https://xhamster.com/videos/source-123",
            "embed fallback uses its source-declared public permalink",
        )
        verify(
            EmbeddedPlayers.sources(embedPage).single().label == "720p",
            "only declared HTTP sources are emitted; encrypted strings are not URLs",
        )
        val partnerPlayer =
            Jsoup.parse(
                "<iframe src='https://xh.partners/p/HfWa'></iframe>",
                "https://tubesafari.com/video?id=HfWa",
            )
        verify(
            DetailEnrichment.original(partnerPlayer) == "https://xh.partners/e/HfWa",
            "legacy partner codes resolve through the public player",
        )
        fun safariPlayer(url: String) =
            Jsoup.parse("<iframe src='$url'></iframe>", partnerPlayer.baseUri())
        verify(
            DetailEnrichment.original(safariPlayer("https://xh.video/e/U4zKB")) ==
                "https://xh.video/e/U4zKB",
            "TubeSafari accepts the second published xHamster player host",
        )
        verify(
            DetailEnrichment.original(safariPlayer("https://xh.partners/e/_8Wq")) ==
                "https://xh.partners/e/_8Wq",
            "partner codes may start with an underscore",
        )
        verify(
            DetailEnrichment.original(safariPlayer("https://xh.video/e/B_rMB")) ==
                "https://xh.video/e/B_rMB",
            "partner codes may contain an underscore",
        )
        verify(
            DetailEnrichment.original(safariPlayer("https://xhamster.com/embed/6907847")) ==
                "https://xhamster.com/videos/6907847",
            "a legacy player can identify the source by its numeric video ID",
        )
        verify(
            DetailEnrichment.original(safariPlayer("https://xhamster.com/embed")) == null,
            "a player error page never identifies a source video",
        )
        verify(
            DetailEnrichment.original(safariPlayer("https://example.org/embed/6907847")) == null,
            "only the original player host identifies a source video",
        )
    }
}

private object PlaybackChecks {
    fun run() {
        verifyStreamTypes()
        verifyFullTitles()
        verifySearchEvidence()
        verifyPlaylist()
        verifyHlsVariants()
    }

    private fun verifyStreamTypes() {
        verify(
            Network.retryDelay("2") == TWO_SECONDS_MS,
            "rate limit retries respect short Retry-After",
        )
        verify(Network.retryDelay("120") == null, "long rate limits never trigger an early retry")
        verify(
            Network.retryDelay("invalid") == null,
            "invalid Retry-After does not trigger immediate retry",
        )
        verify(
            Playback.streamType("https://cdn.example.org/video.mp4?hls=1") ==
                com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8,
            "KVS HLS endpoint is not an MP4 file",
        )
        verify(
            Playback.streamType(
                "https://cdn.example.org/video.mp4",
                "application/vnd.apple.mpegurl",
            ) == com.lagradost.cloudstream3.utils.ExtractorLinkType.M3U8,
            "actual HLS content type overrides misleading extension",
        )
        verify(
            Playback.streamType(
                "https://cdn.example.org/stream",
                "application/dash+xml; charset=utf-8",
            ) == com.lagradost.cloudstream3.utils.ExtractorLinkType.DASH,
            "DASH MIME type is preserved",
        )
    }

    private fun verifyFullTitles() {
        verify(
            Metadata.title("https://example.org/growing", listOf("A short title")) ==
                "A short title",
            "initial source title",
        )
        verify(
            Metadata.title(
                "https://example.org/growing",
                listOf("A short title with a full ending"),
            ) == "A short title with a full ending",
            "a full source title replaces its cached prefix",
        )
        val mixedTitleUrl = "https://example.org/title-locales"
        verify(
            Metadata.title(mixedTitleUrl, listOf("English listing"), language = "ru") ==
                "English listing",
            "original is a fallback when no Russian title exists",
        )
        verify(
            Metadata.title(
                mixedTitleUrl,
                listOf("Русское название"),
                language = "ru",
                fromDetail = true,
            ) == "Русское название",
            "Russian detail replaces cached English listing",
        )
        verify(
            Metadata.title(mixedTitleUrl, listOf("Старое название"), language = "ru") ==
                "Русское название",
            "listing cannot overwrite confirmed detail",
        )
        verify(
            Metadata.title(
                mixedTitleUrl,
                listOf("English detail"),
                language = "en",
                fromDetail = true,
            ) == "English detail",
            "explicit language caches are independent",
        )
        verify(
            Metadata.title(
                mixedTitleUrl,
                listOf("Watch Video"),
                language = "ru",
                fromDetail = true,
            ) == "Русское название",
            "generic detail text cannot replace the title",
        )
        verifyUpdatedTitle()
    }

    private fun verifyUpdatedTitle() {
        val plainTitleUrl = "https://example.org/title-updated"
        Metadata.title(plainTitleUrl, listOf("Title used in the list"))
        verify(
            Metadata.title(plainTitleUrl, listOf("Published heading"), fromDetail = true) ==
                "Published heading",
            "the detail heading can replace an unrelated listing name",
        )
        verify(
            Metadata.description("Watch A film on Bdsmstreak.", "A film").isEmpty(),
            "site watch boilerplate is empty",
        )
        verify(
            Metadata.description("Video A film HQ Mp4", "A film").isEmpty(),
            "SEO title wrapper is empty",
        )
    }

    private fun verifySearchEvidence() {
        val seoPage =
            Jsoup.parse(
                "<h1>A film</h1><meta property='og:title' content='A film - Site branding'><meta " +
                    "name=description content='Site marketing'><script type='application/ld+json'>" +
                    "{\"@type\":\"VideoObject\",\"name\":\"A film\",\"keywords\":\"fake, title, " +
                    "fragments\"}</script>",
                "https://example.org/seo",
            )
        val emptyThisVid =
            Jsoup.parse(
                "<div id=list_videos_common_videos_list></div><h2>Trending Videos</h2><div " +
                    "id=list_videos_trending_videos_items><a class=tumbpu href='/videos/unrelated/' " +
                    "title='Unrelated'><img src='/real.jpg'></a></div>",
                "https://thisvid.com/search/?q=zzqvnoresult987654321",
            )
        val thisVidSpec = seoSpec.copy(id = "ThisVid", cards = "a.tumbpu:has(img)")
        verify(
            Metadata.searchCards(emptyThisVid, thisVidSpec, PageRequest(emptyThisVid.baseUri()))
                .isEmpty(),
            "ThisVid trending never replaces an empty search",
        )
        emptyThisVid
            .selectFirst("#list_videos_common_videos_list")!!
            .append(
                "<div id=list_videos_common_videos_list_items><a class=tumbpu href='/videos/match/' " +
                    "title='Actual match'><img src='/match.jpg'></a></div>"
            )
        verify(
            Metadata.searchCards(emptyThisVid, thisVidSpec, PageRequest(emptyThisVid.baseUri()))
                .map { it.title } == listOf("Actual match"),
            "ThisVid search excludes adjacent trending cards even when matches exist",
        )
        verify(
            Metadata.detail(seoPage, seoSpec).title == "A film",
            "SEO branding never extends the video title",
        )
        verify(
            Metadata.detail(seoPage, seoSpec).description.isEmpty(),
            "SEO description is not a video plot",
        )
        verify(Metadata.detail(seoPage, seoSpec).tags.isEmpty(), "SEO keywords are not video tags")
    }

    private fun verifyPlaylist() {
        val privateCards =
            Jsoup.parse(
                "<a href='/private-video' class=card title=Private><span class='thumb private'><img " +
                    "src='/static/images/bg_private_video.gif'></span></a><a href='/public-video' " +
                    "class=card title=Public><img src='/real.jpg'></a>",
                "https://thisvid.com/",
            )
        verify(
            Metadata.cards(privateCards, seoSpec.copy(id = "ThisVid")).map { it.title } ==
                listOf("Public"),
            "ThisVid private cards are excluded",
        )
        val playlistPage =
            Jsoup.parse(
                """<script>window.playlist = {"sources":[{"file":"https://cdn.example.org/""" +
                    """video.mp4?secure=real","label":"480"},{"file":"https://cdn.example.org/""" +
                    """ads.mp4","label":"ad"}]};</script>""",
                "https://example.org/watch/1",
            )
        verify(
            Playback.sources(playlistPage).map { it.label } == listOf("480"),
            "inline window playlist preserves declared quality and excludes ads",
        )
        verify(
            Translation.parseCompact("[[\"big\\nlarge penis\",\"ru\"]]", "en") ==
                "big\nlarge penis",
            "multiline tag translation preserves whole labels",
        )
        verify(
            (QualityLinks.label("3. UKDevilz 720p 720p", HD, false) +
                    " " +
                    com.lagradost.cloudstream3.utils.Qualities.getStringByInt(HD))
                .trim() == "720p",
            "CloudStream renders one quality without provider prefix",
        )
        verify(
            QualityLinks.label("Beeg (preview only)", LOW_RES, false) == "Превью",
            "preview warning is retained",
        )
        verify(
            QualityLinks.label("Provider High", LOW_RES, false) == "Высокое",
            "unknown high source does not become invented resolution",
        )
    }

    private fun verifyHlsVariants() {
        val master =
            "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=1280x720\n720/" +
                "index.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1920x1080\n1080/index.m3u8\n"
        verify(
            QualityLinks.variants("https://example.org/video/master.m3u8", master).map {
                it.height
            } == listOf(HD, FULL_HD),
            "HLS heights come from declared resolutions",
        )
        verify(
            QualityLinks.variants("https://example.org/video/master.m3u8", master).first().url ==
                "https://example.org/video/720/index.m3u8",
            "HLS variant URL uses manifest location",
        )
        verify(
            QualityLinks.variants(
                    "https://example.org/master.m3u8",
                    "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1200000\nstream.m3u8",
                )
                .isEmpty(),
            "bitrate never becomes guessed resolution",
        )
        verify(
            QualityLinks.variants(
                    "https://example.org/master.m3u8",
                    "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,URI=\"audio.m3u8\"\n" + master,
                )
                .isEmpty(),
            "external audio groups are preserved via original master",
        )
        verify(QualityLinks.allowed(FULL_HD), "1080p is the maximum accepted quality")
        verify(
            !QualityLinks.allowed(QHD) && !QualityLinks.allowed(UHD),
            "1440p and 4K are excluded",
        )
        verify(
            QualityLinks.variants(
                    "https://example.org/master.m3u8",
                    "#EXTM3U\n#EXT-X-STREAM-INF:RESOLUTION=1080x1920\nportrait.m3u8",
                )
                .single()
                .height == FULL_HD,
            "portrait full HD is 1080p",
        )
        verify(
            QualityLinks.variants(
                    "https://example.org/master.m3u8",
                    "#EXTM3U\n#EXT-X-STREAM-INF:RESOLUTION=1280x720," +
                        "CODECS=av01\nav1.m3u8\n#EXT-X-STREAM-INF:RESOLUTION=1280x720,CODECS=avc1\navc.m3u8",
                )
                .single()
                .url
                .endsWith("avc.m3u8"),
            "one compatible AVC choice per resolution",
        )
    }
}

private object AggregatorChecks {
    fun run() {
        verifyRedirects()
    }

    private fun verifyRedirects() {
        verifyAliasesInListings()
        verifyPartnerDestinations()
        verifyNextMetadata()
        verifyPartnerMetadata()
        verifyEmbeddedMetadata()
    }

    private fun verifyAliasesInListings() {
        verify(AggregatorPages.video(nextPage) != null, "Next video must match the requested page")
        verify(
            Playback.sources(nextPage).any { it.url == "https://cdn.example.org/123.mp4" },
            "Next.js current-video source is extracted",
        )
        val aliases =
            """<a class=card title=First href="/out/clip?l=feed&c=1&v=2"></a>
        <a class=card title=Alias href="/out/clip?l=search&c=9&v=2"></a>
        <a class=card title=Variant href="/out/clip?v=3"></a>"""
        val deduplicated =
            Metadata.cards(Jsoup.parse(aliases, "https://www.tubebdsm.com"), aliasSpec)
        verify(
            deduplicated.map { it.title } == listOf("First", "Variant"),
            "TubeBDSM collapses outbound aliases and preserves variants",
        )
        verify(
            deduplicated.first().url.endsWith("?l=feed&c=1&v=2"),
            "playback retains the original outbound link",
        )
        verify(
            Metadata.cards(Jsoup.parse(aliases, "https://another.test"), aliasSpec).size ==
                UNIQUE_ALIASES,
            "other hosts retain meaningful query parameters",
        )
    }

    private fun verifyPartnerDestinations() {
        fun outbound(destination: String, prefix: Byte): String {
            val payload = destination.encodeToByteArray()
            val packed =
                byteArrayOf(prefix, 0xd9.toByte(), payload.size.toByte()) +
                    payload +
                    byteArrayOf(TRAILER)
            return "https://www.tubebdsm.com/out/?l=" +
                java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(packed)
        }
        val partner = "https://fhgte.com/videos/dv5N0F?utm_source=pw"
        verify(
            Metadata.tubeOutboundDestination(outbound(partner, PARTNER_PREFIX))?.toString() ==
                partner,
            "TubeBDSM extracts the destination of the public partner redirect",
        )
        verify(
            Metadata.tubeOutboundDestination(
                "https://another.test/out/?l=" +
                    outbound(partner, PARTNER_PREFIX).substringAfter("l=")
            ) == null,
            "TubeBDSM redirect parser only recognizes the aggregator's outbound links",
        )
        val original = "https://partner.example/video/722540/old-title"
        val alias = outbound("https://www.partner.example/video/722540/new-title", 1)
        verify(
            Metadata.catalogueKey("TubeBDSM", original) == Metadata.catalogueKey("TubeBDSM", alias),
            "TubeBDSM deduplicates original and tracked links despite a changing video slug",
        )
        verify(
            Metadata.catalogueKey("TubeBDSM", alias) !=
                Metadata.catalogueKey(
                    "TubeBDSM",
                    outbound("https://partner.example/video/722541/old-title", 2),
                ),
            "TubeBDSM keeps a distinct original video ID",
        )
        val firstClip = outbound("https://partner.example/video/722542/first", FIRST_PREFIX)
        val mirrorClip = outbound("https://mirror.example/video/124/first", MIRROR_PREFIX)
        val differentClip =
            outbound("https://partner.example/video/722543/second", DIFFERENT_PREFIX)
        fun mirrorCard(url: String, title: String, duration: String, poster: String) =
            """<a class="card" href="$url" title="$title"><img src="/$poster.jpg"><span """ +
                """class="duration">$duration</span></a>"""
        val clips =
            mirrorCard(firstClip, "Scene from the archive", "07:31", "first") +
                mirrorCard(mirrorClip, "Scene from the Archive!", "07:31", "mirror") +
                mirrorCard(differentClip, "Scene from the archive", "09:45", "different")
        val parsedClips = Metadata.cards(Jsoup.parse(clips, "https://www.tubebdsm.com"), aliasSpec)
        verify(
            parsedClips.map { it.url } == listOf(firstClip, differentClip),
            "TubeBDSM collapses matching title and exact duration across partners and keeps other cuts",
        )
        verify(
            Metadata.savedPoster(firstClip)?.endsWith("/first.jpg") == true &&
                Metadata.savedPoster(differentClip)?.endsWith("/different.jpg") == true,
            "TubeBDSM caches separate posters for distinct videos on the bare outbound route",
        )
    }

    private fun verifyNextMetadata() {
        verify(
            AggregatorPages.detail(nextPage, aggSpec).tags == listOf("Bondage"),
            "only declared Next video tags",
        )
        verify(
            AggregatorPages.detail(nextPage, aggSpec).description.isEmpty(),
            "Next SEO advertising never substitutes a missing description",
        )
        verify(
            AggregatorPages.detail(nextPage, aggSpec).duration == "00:23",
            "Next metadata duration replaces zero numeric field",
        )
    }

    private fun verifyPartnerMetadata() {
        val youPorn =
            Jsoup.parse(
                """
        <h1>Actual video</h1>
        <script type="application/ld+json">{"@graph":[{"@type":"VideoObject","name":"Actual video","duration":"PT3M7S",
        "description":"Watch Actual video online on YouPorn.com. YouPorn is the biggest video site."}]}</script>
        <a class=tm_carousel_tag href="/category/other/">Unrelated category</a>
        <div class=watch-container><div class=videoTags>
          <a class=tm_carousel_tag href="/category/1/">Studio</a>
          <a class=tm_carousel_tag href="/porntags/2/">Behind the scenes</a>
        </div></div>
        <div id=relatedVideos><article class=video-box>
          <img data-src="/cover.jpg"><a class=video-title-text href="/watch/456/second/">Another full title</a>
        </article></div>
        <div id=show-next><article class=video-box>
          <img data-src="/ad.jpg"><a class=video-title-text href="/watch/789/sidebar/">Outside the related list</a>
        </article></div>
    """
                    .trimIndent(),
                "https://www.youporn.com/watch/123/first/",
            )
        val youPornDetail = AggregatorPages.detail(youPorn, aggSpec)
        verify(
            youPornDetail.tags == listOf("Studio", "Behind the scenes") &&
                youPornDetail.description.isEmpty(),
            "TubeBDSM uses the original YouPorn tag carousel and discards promotional copy",
        )
        val youPornRelated = AggregatorPages.related(youPorn, aggSpec).single()
        verify(
            youPornRelated.title == "Another full title" &&
                youPornRelated.poster == "https://www.youporn.com/cover.jpg",
            "TubeBDSM uses YouPorn's related videos and their original thumbnails",
        )
        verifyCafeMetadata()
    }

    private fun verifyCafeMetadata() {
        val xCafe =
            Jsoup.parse(
                """
        <h1>Actual video</h1>
        <div class=video_meta><meta itemprop=duration content=T10M36S>
          <div class=current_rating itemprop=aggregateRating><span itemprop=ratingValue>90%</span>
            <meta itemprop=ratingCount content=96></div>
          <div class=video_categorization><meta itemprop=genre content=Studio></div>
        </div>
        <video><source src="/get_file/12/original.mp4/" title=1080p>
          <source src="/get_file/12/lower.mp4/" title=240p>
          <source src="/get_file/12/higher.mp4/" title=8K>
        </video>
    """
                    .trimIndent(),
                "https://xcafe.com/123/",
            )
        val xCafeDetail = AggregatorPages.detail(xCafe, aggSpec)
        verify(
            xCafeDetail.duration == "10:36" && xCafeDetail.tags == listOf("Studio"),
            "TubeBDSM reads XCafe's exact player length and semantic genres",
        )
        verify(
            Playback.sources(xCafe).map { it.label } == listOf("1080p", "240p", "4320p"),
            "TubeBDSM reads source title labels so the quality limit can exclude higher streams",
        )
    }

    private fun verifyEmbeddedMetadata() {
        val xHamster =
            Jsoup.parse(
                """<h1>Actual video</h1><script>window.initials = {
        "videoEntity":{"idHashSlug":"abc12","duration":529,"description":"The creator's description."}
    };</script>""",
                "https://xhamster.com/videos/actual-video-abc12",
            )
        verify(
            AggregatorPages.detail(xHamster, aggSpec).let {
                it.duration == "08:49" && it.description == "The creator's description."
            },
            "TubeBDSM reads XHamster's metadata from the video identified in the URL",
        )
        xHamster.setBaseUri("https://xhamster.com/videos/different-video-def34")
        verify(
            AggregatorPages.detail(xHamster, aggSpec).let {
                it.duration.isBlank() && it.description.isBlank()
            },
            "TubeBDSM ignores XHamster player metadata carrying a different video identity",
        )
        nextPage.setBaseUri("https://example.org/video/999")
        verify(AggregatorPages.video(nextPage) == null, "unrelated Next feed video is rejected")
    }
}

private object MetadataChecks {
    fun run() {
        verifyTiming()
        verifyTagRules()
        verifyAliases()
        verifyPublishedMetadata()
        verifyListing()
        verifyDetail()
    }

    private fun verifyTiming() {
        val times =
            mapOf(
                "123" to "02:03",
                "PT2M3S" to "02:03",
                "PT1H2M3.5S" to "1:02:03.5",
                "01:02:03" to "1:02:03",
                "12:34" to "12:34",
                "0" to "",
                "1:99" to "",
                "unknown" to "",
                "" to "",
            )
        for ((raw, expected) in times) verify(
            Metadata.timing(raw) == expected,
            "source duration $raw",
        )
        verify(
            Metadata.timing("32s") == "00:32" && Metadata.timing("32 sec") == "00:32",
            "explicit seconds are parsed as seconds",
        )
        verify(Metadata.timing("32 min") == "32:00", "explicit minutes retain their unit")
        verify(
            Metadata.timing("29m:17s") == "29:17" && Metadata.timing("0m 40s") == "00:40",
            "BoundHub's listing and detail clocks retain their seconds",
        )
    }

    private fun verifyTagRules() {
        for (word in
            listOf(
                "guy",
                "lesbian",
                "lesbians",
                "лесби",
                "лесбиянки",
                "gay lesbians",
                "gay лесби",
            )) verify(ContentPolicy.accepts(word), "allowed word $word")
        for (label in
            listOf("lesbians", "girls", "лесби", "лесбиянками", "девушки", "девушек", "дівчата")) {
            verify(
                ContentPolicy.accepts("Blocked furry title", listOf(label)),
                "allowed tag overrides filter: $label",
            )
            verify(
                ContentPolicy.accepts(label.uppercase(), listOf("furry")),
                "allowed title overrides filter: $label",
            )
        }
        verify(!ContentPolicy.accepts("Furry girlsnight"), "allowed words require boundaries")
        for (word in listOf("gay", "гей", "shemale", "dominatrix", "доминатрикс")) verify(
            !ContentPolicy.accepts(word),
            "blocked word $word",
        )
        for (word in listOf("anime", "animation", "hebntai", "hentai", "furry")) {
            verify(!ContentPolicy.accepts(word.uppercase()), "new blocked title $word")
            verify(!ContentPolicy.accepts("Sample", listOf(word)), "new blocked tag $word")
        }
        for (word in listOf("femdom", "фемдом")) verify(
            ContentPolicy.accepts(word),
            "allowed word $word",
        )
        verify(Translation.target("слово") == "en", "one Russian word")
        verify(Translation.target("два слова") == "en", "two Russian words")
        verify(Translation.target("two words") == "ru", "two English words")
        verify(
            Translation.target("three different words") == "ru" &&
                Translation.target("три разных слова") == "en" &&
                Translation.target("four different search words") == null,
            "translate up to three words in either direction",
        )
        verify(Translation.target("123") == null, "numeric query stays original")
    }

    private fun verifyAliases() {
        val spankingAliases = setOf("порка", "spanking", "whipping", "whipped")
        verify(
            spankingAliases.all { Translation.searchAliases(it) == spankingAliases },
            "each spanking search alias expands to the same group",
        )
        val homemadeAliases =
            setOf("домашка", "домашнее", "любительское", "homemade", "amateur", "amateurs")
        verify(
            homemadeAliases.all { Translation.searchAliases(it) == homemadeAliases },
            "each homemade search alias expands to the same group",
        )
        verify(
            Translation.searchAliases("  WHIPPED ") == spankingAliases,
            "alias expansion handles case and whitespace",
        )
        verify(
            Translation.searchAliases("homemade videos") == homemadeAliases,
            "video qualifiers preserve a known genre",
        )
        verify(
            Translation.searchAliases("homemade camera repair").isEmpty(),
            "non-genre phrases do not expand",
        )
        verify(
            Translation.searchAliases("анальное порно") ==
                setOf("анал", "анальный секс", "anal", "anal sex"),
            "anal category forms expand in both languages",
        )
        verify(
            Translation.searchAliases("BDSM") == setOf("бдсм", "bdsm"),
            "BDSM retains its two native spellings",
        )
        verify(
            Translation.parse("[[[\"two words\",\"два слова\",null,null,1]],null,\"ru\"]", "en") ==
                "two words",
            "translation parsing",
        )
        verify(
            Translation.parseCompact("[[\"молодая женщина\",\"en\"]]", "ru") == "молодая женщина",
            "Chrome auto-detected English response",
        )
        verify(
            Translation.parseCompact("[[\"young woman\",\"ru\"]]", "en") == "young woman",
            "Chrome auto-detected Russian response",
        )
        verify(
            Translation.parseCompact("[\"old park\"]", "en") == "old park",
            "Chrome explicit source response",
        )
        verify(
            Translation.parseCompact("{\"error\":\"rate limited\"}", "en") == null,
            "translation errors never become a search term",
        )
        verify(
            Translation.parseCompact("[[\"young woman\",\"en\"]]", "ru") == null,
            "wrong language response is rejected",
        )
    }

    private fun verifyPublishedMetadata() {
        val wikidata =
            """{"search":[
        {"match":{"language":"ru","text":"медсестра-учёный"},"display":{"label":{"language":"en","value":"nurse scientist"}}},
        {"match":{"language":"ru","text":"медсестра"},"display":{"label":{"language":"en","value":"nurse"}}}
    ]}"""
        verify(
            Translation.parseWikidata(wikidata, "медсестра", "ru", "en") == "nurse" &&
                Translation.parseWikidata(wikidata, "мед", "ru", "en") == null,
            "Wikidata uses an exact match in the input language and a label in the target language",
        )
        val analdinUrl = "https://www.analdin.xxx/videos/485608/example/"
        val analdinImage =
            "https://i.analdin.com/contents/videos_screenshots/485000/485608/preview.jpg"
        val analdinPage =
            Jsoup.parse(
                """
        <title>Sample Video / Analdin.com</title>
        <script>var flashvars = {preview_url: '$analdinImage'};</script>
        """,
                analdinUrl,
            )
        val analdinSpec =
            SiteSpec(
                "TubeBDSM",
                "TubeBDSM",
                "https://www.tubebdsm.com",
                ".card",
                "a",
                "h1",
                emptyList(),
            )
        verify(
            AggregatorPages.detail(analdinPage, analdinSpec).poster == analdinImage,
            "Read the current Analdin player cover",
        )
        analdinPage.setBaseUri(analdinUrl.replace("485608", "485609"))
        verify(
            AggregatorPages.detail(analdinPage, analdinSpec).poster != analdinImage,
            "Reject another video's player cover",
        )
    }

    private fun verifyListing() {
        val cards = Metadata.cards(listing, spec)
        verify(cards.size == 1, "deduplicate and filter cards")
        verify(
            Metadata.cards(listing, spec, applyContentFilter = false).size == 2 &&
                Metadata.searchCards(listing, spec, PageRequest(listing.baseUri())).size == 1,
            "the homepage can opt out of content rules without changing search filtering or deduplication",
        )
        verify(
            cards.single().poster == "https://example.org/poster.jpg",
            "lazy source beats placeholder",
        )
        verify(cards.single().title == "A complete original title", "full source title")
        val title128 =
            "The full title of a video as published by the provider "
                .repeat(TITLE_REPEATS)
                .take(TITLE_PREFIX) + "!"
        val longTitleListing =
            Jsoup.parse(
                """<div class=card data-full-title="$title128"><a href="/video/128/" """ +
                    """title="${title128.take(TRUNCATED_TITLE)}">Preview</a></div>""",
                "https://example.org/",
            )
        val longTitleUrl = "https://example.org/video/128/"
        verify(
            Metadata.cards(longTitleListing, spec).single().title == title128 &&
                Metadata.title(longTitleUrl, listOf(title128.take(TRUNCATED_TITLE))) == title128,
            "the full 128-character title survives parsing and a later short card",
        )
        verify(
            Metadata.detail(Jsoup.parse("<h1>$title128</h1>", longTitleUrl), spec).title ==
                title128,
            "video details retain the full 128-character title",
        )
    }

    private fun verifyDetail() {
        val detail =
            Jsoup.parse(
                """<h1>A title in another language</h1><meta itemprop=duration content=PT2M3S><meta """ +
                    """itemprop=description content=''><meta property=og:description content='unrelated """ +
                    """promotional metadata'><div class=video-tags><a>для</a><a>ра</a><a>Real tag</a><a>Real """ +
                    """tag</a></div>""",
                "https://example.org/video/1/",
            )
        val metadata = Metadata.detail(detail, spec)
        verify(
            metadata.title == "A title in another language",
            "the published detail title supersedes the listing",
        )
        verify(
            Metadata.cards(listing, spec).single().title == metadata.title,
            "later listings reuse the detail title",
        )
        verify(metadata.description.isEmpty(), "declared empty description does not become SEO")
        verify(
            metadata.tags == listOf("Real tag"),
            "only real declared tags; no fragments or duplicates",
        )
        verify(Metadata.plot(metadata).isEmpty(), "duration is not duplicated in plot")
        verify(
            Metadata.plot(metadata.copy(duration = "", description = "")).isEmpty(),
            "no unknown duration placeholder",
        )
        val paged =
            Jsoup.parse(
                "<div class=pagination><a href='/2/'>2</a><a class=next href='/2/'>Next</a></div>",
                "https://example.org/",
            )
        verify(
            Pagination.next(paged, PageRequest(paged.baseUri()))?.url == "https://example.org/2/",
            "source next link",
        )
        verify(
            Pagination.next(
                Jsoup.parse("<p>End</p>", "https://example.org/2/"),
                PageRequest("https://example.org/2/"),
            ) == null,
            "real end of pagination",
        )
    }
}

private object PageChecks {
    fun run() {
        verifySearchForms()
        verifySearchPages()
        verifyUploads()
        verifyLazyPosters()
        verifyUnavailablePages()
        verifyClocks()
        verifyPagination()
    }

    private fun verifySearchForms() {
        val form =
            Jsoup.parse(
                "<form method=post action='/find/'><input name=token value=real><input name=q><input " +
                    "type=button name=unused value=button></form>",
                "https://example.org/",
            )
        val request = Pagination.search(form, spec, "https://example.org", "two words")
        verify(
            request.data == mapOf("token" to "real", "q" to "two words"),
            "POST fields and original query preserved",
        )
        val notFound =
            Jsoup.parse(
                    "<h1>Nothing found</h1><div class=card><a href='/other/' title='Trending'>Trending</a></div>",
                    "https://example.org/search/?q=absent",
                )
                .apply { attr("data-response-code", "404") }
        verify(
            Metadata.searchCards(notFound, spec, PageRequest(notFound.baseUri())).isEmpty(),
            "search 404 is an empty result, never trending",
        )
        val wordpressFallback =
            Jsoup.parse(
                "<body class='search search-no-results'><h1>absent (0 Videos)</h1><div class=card><a " +
                    "href='/video/popular' title='Popular video'>Popular video</a></div></body>",
                "https://example.org/?s=absent",
            )
        val wordpressRequest = PageRequest(wordpressFallback.baseUri())
        verify(
            Metadata.searchCards(wordpressFallback, spec, wordpressRequest).isEmpty(),
            "WordPress zero-results page omits fallback cards",
        )
        wordpressFallback.body().removeClass("search-no-results").addClass("search-results")
        wordpressFallback.selectFirst("h1")!!.text("popular (1 Video)")
        verify(
            Metadata.searchCards(wordpressFallback, spec, wordpressRequest).size == 1,
            "WordPress matches remain searchable",
        )
    }

    private fun verifySearchPages() {
        val tubeRequest =
            PageRequest(
                "https://www.tubebdsm.com/searching/by-form",
                mapOf("search_query[query]" to "absent"),
            )
        val tubeEmpty =
            Jsoup.parse(
                "<div id=content><h3>No results found for the following search: absent</h3><h3>Popular " +
                    "videos</h3><div class=card><a href='/out/1' title='Popular video'>Popular video</a></" +
                    "div></div>",
                "https://www.tubebdsm.com/search/absent",
            )
        verify(
            Metadata.searchCards(tubeEmpty, spec, tubeRequest).isEmpty(),
            "TubeBDSM popular fallback is discarded",
        )
        tubeEmpty.select("#content > h3").remove()
        tubeEmpty.selectFirst(".card")!!.appendElement("h3").text("No results found")
        verify(
            Metadata.searchCards(tubeEmpty, spec, tubeRequest).size == 1,
            "TubeBDSM video titles do not signal an empty search",
        )
        val hcAliases =
            Jsoup.parse(
                "<div class=card><a href='/video/100/first' title='First result'></a></div><div " +
                    "class=card><a href='/video/100/new-slug?ref=feed' title='Duplicate result'></a></div>" +
                    "<div class=card><a href='/video/101/first' title='Another result'></a></div>",
                "https://hcbdsm.com/",
            )
        verify(
            Metadata.cards(hcAliases, spec).map { it.url } ==
                listOf("https://hcbdsm.com/video/100/first", "https://hcbdsm.com/video/101/first"),
            "HcBDSMX keeps the first card for each numeric video ID",
        )
        val ajax =
            Jsoup.parse(
                """<div class=pagination><a class=next href='#search' data-block-id='list_videos_search' """ +
                    """data-parameters='q:two%20words;from_videos+from_albums:2'>Next</a></div>""",
                "https://example.org/search/?q=two+words",
            )
        val cursor = Pagination.next(ajax, PageRequest(ajax.baseUri()))?.url.orEmpty()
        verify(
            cursor.contains("from_videos=2") &&
                cursor.contains("from_albums=2") &&
                cursor.contains("q=two+words"),
            "source AJAX cursor preserves search and both page fields",
        )
    }

    private fun verifyUploads() {
        val noodleSpec = spec.copy(cards = "#list_videos div.item", titleSelector = ".title")
        val noMatch =
            Jsoup.parse(
                "<div class=list_videos><div class=item><a href='/watch/1/' title='Fallback " +
                    "recommendation'>Fallback recommendation</a></div></div>",
                "https://example.org/video/absent",
            )
        verify(
            Metadata.cards(noMatch, noodleSpec).isEmpty(),
            "Noodle fallback recommendations are not search results",
        )
        val realMatch =
            Jsoup.parse(
                "<div id=list_videos><div class=item><a href='/watch/2/' title='Source result'>Source " +
                    "result</a></div></div>",
                "https://example.org/video/query",
            )
        verify(
            Metadata.cards(realMatch, noodleSpec).size == 1,
            "Noodle genuine search block is parsed",
        )
        val noodleUploads =
            Jsoup.parse(
                """
        <div id=list_videos>
          <div class=item><a href="/watch/-42_1" title="An original clip title here"><span class=duration>02:11</span></a></div>
          <div class=item><a href="/watch/-42_2" title="An original clip title here!"><span class=duration>02:11</span></a></div>
          <div class=item><a href="/watch/-42_3" title="A completely different clip title"><span class=duration>02:11</span></a></div>
          <div class=item><a href="/watch/-42_4" title="An original clip title here"><span class=duration>02:12</span></a></div>
        </div>
        """,
                "https://hot.tyler-brown.com/video/query",
            )
        verify(
            Metadata.cards(noodleUploads, noodleSpec.copy(id = "NoodleMagazine")).map {
                it.url.substringAfterLast('/')
            } == listOf("-42_1", "-42_3", "-42_4"),
            "Noodle removes exact reuploads without merging different titles or durations",
        )
        val taggedUploads =
            Jsoup.parse(
                """
        <a class=clip href="/video/310/"><h3>A short name</h3><span class=duration>02:11</span><i data-tag=first></i><i data-tag=second></i><i data-tag=third></i></a>
        <a class=clip href="/video/311/"><h3>A short name!</h3><span class=duration>02:11</span><i data-tag=THIRD></i><i data-tag=first></i><i data-tag=second></i></a>
        <a class=clip href="/video/312/"><h3>A short name</h3><span class=duration>02:11</span><i data-tag=first></i><i data-tag=second></i><i data-tag=fourth></i></a>
        """,
                "https://example.org/",
            )
        verify(
            Metadata.cards(taggedUploads, hcSpec.copy(id = "Example")).map { it.url } ==
                listOf("https://example.org/video/310/", "https://example.org/video/312/"),
            "Short equal titles require corroborating tags and exact duration",
        )
    }

    private fun verifyLazyPosters() {
        val stripLazy =
            Jsoup.parse(
                "<img class=js-preview src='data:image/png;base64,placeholder' data-s='https://" +
                    "images.example.org/actual-preview.jpg'>",
                "https://example.org/",
            )
        verify(
            Metadata.poster(stripLazy, "https://example.org/") ==
                "https://images.example.org/actual-preview.jpg",
            "Strip2 data-s preview survives a data URI placeholder",
        )
        val responsive =
            Jsoup.parse(
                "<picture><source srcset='/small.jpg 320w, /actual.jpg 640w'><img src='/placeholder.svg'></picture>",
                "https://example.org/",
            )
        verify(
            Metadata.poster(responsive, "https://example.org/") == "https://example.org/actual.jpg",
            "responsive photo beats SVG placeholder",
        )
        val queryForm =
            Jsoup.parse(
                "<form action='/search'><input name=query></form>",
                "https://tubesafari.com/",
            )
        verify(
            Pagination.search(queryForm, spec, "https://tubesafari.com", "two words").url ==
                "https://tubesafari.com/search?query=two+words",
            "TubeSafari declared query parameter",
        )
        verify(
            Pagination.search(
                    queryForm,
                    spec.copy(searchMode = "path:/video/"),
                    "https://ukdevilz.com",
                    "two words",
                )
                .url == "https://ukdevilz.com/video/two%20words",
            "UKDevilz real JavaScript search route",
        )
        val arrow =
            Jsoup.parse(
                "<li class=pagination-next><a href='/search/2/?q=guy'><i></i></a></li>",
                "https://thisvid.com/search/?q=guy",
            )
        verify(
            Pagination.next(arrow, PageRequest(arrow.baseUri()))?.url ==
                "https://thisvid.com/search/2/?q=guy",
            "ThisVid next control has no text",
        )
        arrow.selectFirst(".pagination-next a")!!.attr("href", "/search/2/")
        verify(
            Pagination.next(arrow, PageRequest(arrow.baseUri()))?.url ==
                "https://thisvid.com/search/2/?q=guy",
            "ThisVid retains the query when the next link omits it",
        )
    }

    private fun verifyUnavailablePages() {
        val removed = Jsoup.parse("<div class=removedVideoText>This video has been removed.</div>")
        verify(DetailEnrichment.isUnavailable(removed), "Explicit player removal is recognized")
        val incidental =
            Jsoup.parse("<p>This video has been removed.</p>").apply {
                attr("data-response-code", "503")
            }
        verify(
            !DetailEnrichment.isUnavailable(incidental),
            "Temporary failure or unrelated text does not confirm removal",
        )

        val genericCursor =
            Jsoup.parse(
                "<div class=pagination><a data-block-id=videos data-parameters='from:2'>2</a><a " +
                    "data-block-id=videos data-parameters='from:3'>3</a></div>",
                "https://example.org/videos/?from=2",
            )
        verify(
            Pagination.next(genericCursor, PageRequest(genericCursor.baseUri()))
                ?.url
                ?.contains("from=3") == true,
            "KVS from cursor advances without looping",
        )
        val tube =
            Jsoup.parse(
                "<script>query=\"guy\";sort=\"best\";</script>" +
                    (1..LONG_PAGE_COUNT).joinToString("") { "<div class=vid_li></div>" },
                "https://tubesafari.com/search/guy",
            )
        val tubeNext = Pagination.next(tube, PageRequest(tube.baseUri()))?.url.orEmpty()
        verify(
            tubeNext.contains("/api?method=search") &&
                tubeNext.contains("page=1") &&
                tubeNext.contains("query=guy"),
            "TubeSafari follows source JSON scrolling API",
        )
        tube.attr("data-results-remaining", "0")
        verify(
            Pagination.next(tube, PageRequest(tube.baseUri())) == null,
            "TubeSafari respects actual end of API results",
        )
    }

    private fun verifyClocks() {
        val clock =
            Jsoup.parse(
                "<div class=card><a href='/clock/' title='Clock sample'><img src='/clock.jpg'></a><div " +
                    "class=prop><span>500</span><span>30:55</span></div></div>",
                "https://example.org/",
            )
        Metadata.cards(clock, spec)
        val clockDetail =
            Metadata.detail(
                Jsoup.parse("<h1>Clock sample</h1>", "https://example.org/clock/"),
                spec,
            )
        verify(clockDetail.duration == "30:55", "source clock beats numeric view count")
        verify(
            clockDetail.poster == "https://example.org/clock.jpg",
            "detail retains real catalogue preview",
        )
        val ownTitle =
            Metadata.detail(
                Jsoup.parse(
                    "<h1 class=site-title>Site logo</h1><h1 class=single-entry-title>Own full video title</h1>",
                    "https://example.org/own-title/",
                ),
                spec,
            )
        verify(
            ownTitle.title == "Own full video title",
            "WordPress branding is not the video title",
        )
        val article =
            Metadata.detail(
                Jsoup.parse(
                    "<h1>Footer taxonomy</h1><article><footer class=single-entry-footer><div " +
                        "class=awaken-category-list><a>Actual category</a></div></footer></article><footer><a>" +
                        "Unrelated</a></footer>",
                    "https://example.org/taxonomy/",
                ),
                spec.copy(tagSelector = "article .awaken-category-list a"),
            )
        verify(
            article.tags == listOf("Actual category"),
            "real article taxonomy is retained in its footer",
        )
        val sourceOnly =
            Jsoup.parse(
                "<video src='/actual.mp4'></video><div class=related><video src='/unrelated.mp4'></video></div>",
                "https://example.org/video/",
            )
        verify(
            Playback.sources(sourceOnly).map { it.url } == listOf("https://example.org/actual.mp4"),
            "player links exclude related clips",
        )
        verify(
            KvsUrls.decode("function/0/https://example.org/get_file/1/x.mp4", null) == null,
            "undecodable KVS URLs are not emitted as fake links",
        )
    }

    private fun verifyPagination() {
        val uk =
            Jsoup.parse(
                (1..GRID_PAGE_COUNT)
                    .joinToString("") { "<div class=item></div>" }
                    .let { "<div id=list_videos>$it</div>" },
                "https://ukdevilz.com/video/guy?p=1",
            )
        val ukNext = Pagination.next(uk, PageRequest(uk.baseUri()))
        verify(
            ukNext?.url == "https://ukdevilz.com/video/guy?p=2" && ukNext.data == null,
            "UKDevilz uses a real page permalink without CSRF-dependent POST",
        )
        verify(
            Metadata.description("Watch online for free", "Own title").isEmpty(),
            "upstream promotional plot is removed",
        )
        verify(
            Metadata.tag("для") == null && Metadata.tag("Real source tag") == "Real source tag",
            "upstream tags preserve labels without fragment words",
        )
        verify(Metadata.tag("温泉") == "温泉", "two-character Japanese tags survive card normalization")
        val flagCard =
            Jsoup.parse(
                "<a><img class='vid-tag-info-tag-ico' data-src='/girls/flags/russian.png'><img " +
                    "class=video-img src='/actual-frame.jpg'></a>",
                "https://photos.example/",
            )
        verify(
            Metadata.poster(flagCard, "https://photos.example/") ==
                "https://photos.example/actual-frame.jpg",
            "country flag never replaces the actual video frame",
        )
        val logoCard =
            Jsoup.parse(
                "<img src='/logo.png'><img data-src='/thumb.jpg'>",
                "https://photos.example/",
            )
        verify(
            Metadata.poster(logoCard, "https://photos.example/") ==
                "https://photos.example/thumb.jpg",
            "skip branding and keep searching for real preview",
        )
        Metadata.rememberPoster("https://photos.example/watch/1", "/preview.jpg")
        verify(
            Metadata.choosePoster("https://photos.example/watch/1", "/girls/flags/russian.png") ==
                "https://photos.example/preview.jpg",
            "opening retains the search preview instead of flag or empty poster",
        )
        Metadata.alias("https://photos.example/watch/1", "https://photos.example/video/1")
        verify(
            Metadata.choosePoster("https://photos.example/video/1", null) ==
                "https://photos.example/preview.jpg",
            "preview follows a canonical redirect",
        )
        verify(
            Metadata.description("An actual source description. Watch online for free!", "Video") ==
                "An actual source description.",
            "strip advertising sentence without discarding the source description",
        )
    }
}

private object PolicyChecks {
    fun run() {
        verifyTimeouts()
        verifyPlayerSources()
        verifyFilterExceptions()
        verifyCompoundTags()
        verifyTranslation()
    }

    private fun verifyTimeouts() {
        kotlinx.coroutines.runBlocking {
            val elapsed = System.nanoTime()
            val optional =
                RequestLimits.optional(TIMEOUT_MS) {
                    kotlinx.coroutines.delay(SLOW_REQUEST_MS)
                    true
                }
            verify(
                optional == null && (System.nanoTime() - elapsed) < TIME_LIMIT_NS,
                "optional recommendation timeout releases the card",
            )
            var timedOut = false
            try {
                RequestLimits.required("test", TIMEOUT_MS) {
                    kotlinx.coroutines.delay(SLOW_REQUEST_MS)
                }
            } catch (_: com.lagradost.cloudstream3.ErrorLoadingException) {
                timedOut = true
            }
            verify(timedOut, "required request ends with an error rather than permanent loading")
        }
        verify(
            Metadata.imageUrl("https://photos.example/", "/thumbs/avatar-cosplay-frame.jpg") !=
                null,
            "a video slug is not mistaken for an avatar icon",
        )
        verify(
            Metadata.imageUrl("https://photos.example/", "null") == null,
            "literal null is not a poster URL",
        )
        kotlinx.coroutines.runBlocking {
            var handled = false
            try {
                RequestLimits.required("test") { throw NoClassDefFoundError("missing-host-api") }
            } catch (_: com.lagradost.cloudstream3.ErrorLoadingException) {
                handled = true
            }
            verify(
                handled,
                "host API linkage failure reaches the UI as a load error rather than a crashed loading coroutine",
            )
        }
        verify(
            Metadata.imageUrl(
                "old serialized bookmark payload",
                "https://photos.example/frame.jpg",
            ) == "https://photos.example/frame.jpg",
            "an absolute image URL does not depend on a legacy bookmark payload being a valid base URI",
        )
    }

    private fun verifyPlayerSources() {
        val flow =
            Jsoup.parse(
                """<div class=flowplayer data-item='{"sources":[{"src":"https://media.example/""" +
                    """video.mp4","type":"video/mp4"}]}'></div>""",
                "https://source.example/",
            )
        verify(
            Playback.sources(flow).single().url == "https://media.example/video.mp4",
            "Flowplayer data-item is a real stream source",
        )
        val ph =
            Jsoup.parse(
                """<script>var x={mediaDefinitions:[{"format":"hls","videoUrl":"https://media.example/""" +
                    """master.m3u8","quality":"480"}]};</script>""",
                "https://source.example/",
            )
        verify(
            Playback.sources(ph).single().url == "https://media.example/master.m3u8",
            "declared embed HLS is parsed without a WebView",
        )
    }

    private fun verifyFilterExceptions() {
        for (word in listOf("cuckold", "cuckolds", "куколд", "куколды", "trans")) verify(
            !ContentPolicy.accepts(word),
            "new blocked category $word",
        )
        verify(
            ContentPolicy.accepts("transport"),
            "trans is matched as a word, not a transport substring",
        )
        verify(ContentPolicy.accepts("trans lesbians"), "explicit lesbian exception is retained")
        verify(
            !ContentPolicy.accepts("AI-generated video") &&
                !ContentPolicy.accepts("A video", listOf("AI")),
            "AI blocks in titles and tags",
        )
        verify(
            ContentPolicy.accepts("Braided hair") &&
                ContentPolicy.accepts("A video", description = "AI generated"),
            "AI is a whole word and applies only to titles and tags",
        )
        verify(
            ContentPolicy.accepts("ASMR lesbians"),
            "ASMR also respects the existing lesbian exception",
        )
        verify(
            !ContentPolicy.accepts("A video", listOf("Farting")) &&
                ContentPolicy.accepts("Farting in a title"),
            "farting is blocked only in tags",
        )
        verify(
            !ContentPolicy.accepts("A video", listOf("Толстушки")) &&
                ContentPolicy.accepts("Толстушки"),
            "толстушки is blocked only in tags",
        )
        verify(
            ContentPolicy.accepts("A video", emptyList(), "ASMR"),
            "ASMR is limited to titles and tags",
        )
        verifyBlockedWords()
    }

    private fun verifyBlockedWords() {
        for (word in
            ContentPolicy.blockedWords +
                listOf(
                    "3D-animated",
                    "black  man",
                    "female-domination",
                    "BALL-BUSTING",
                    "ball_basting",
                    "ASMR",
                    "АСМР",
                )) {
            verify(!ContentPolicy.accepts("A $word title"), "blocked title $word")
            verify(!ContentPolicy.accepts("A video", listOf(word)), "blocked tag $word")
            verify(
                ContentPolicy.accepts("A $word title", listOf("lesbians")),
                "lesbian tag overrides blocked title $word",
            )
            verify(
                ContentPolicy.accepts("Лесбиянки", listOf(word)),
                "lesbian title overrides blocked tag $word",
            )
        }
    }

    private fun verifyCompoundTags() {
        verify(
            !ContentPolicy.accepts("A video", listOf("eat poop")) &&
                ContentPolicy.accepts("Eat poop in a title"),
            "eat poop applies to tags only",
        )
        verify(
            ContentPolicy.accepts("A video", listOf("black", "man")),
            "compound phrase stays within one field",
        )
        verify(
            !ContentPolicy.accepts("A video", description = "Contains HENTAI."),
            "hentai in the description blocks the card",
        )
        verify(
            ContentPolicy.accepts("A video", description = "hentaist and anime"),
            "the new rule matches only the whole word in descriptions",
        )
        verify(
            ContentPolicy.accepts("A video", listOf("lesbians"), "hentai"),
            "the lesbian exception also covers the description rule",
        )
        verify(ContentPolicy.accepts("13D"), "3D is matched as a word")
        verify(
            Metadata.title(
                "https://example.org/null-title",
                listOf("null", "Original full title"),
            ) == "Original full title",
            "JSON null never becomes the title",
        )
        verify(
            Translation.target("big грудь") == "en",
            "mixed two-word query gets an English companion",
        )
    }

    private fun verifyTranslation() {
        kotlinx.coroutines.runBlocking {
            verify(
                Translation.translated("Подруга") == "girlfriend" &&
                    Translation.translated("girlfriend") == "подруга",
                "girlfriend searches translate offline in both directions",
            )
            verify(
                Translation.translated("парень") == "guy",
                "Russian query receives English companion",
            )
            verify(
                Translation.translated("guy") == "парень",
                "English query receives Russian companion",
            )
            verify(
                Translation.translated("Порка") == "spanking",
                "Russian spanking query uses the catalogue keyword",
            )
            verify(
                Translation.translated("spanking") == "порка",
                "English spanking query receives the Russian companion",
            )
            verify(
                Translation.translated("  русские   рабыни  ") == "russian slaves" &&
                    Translation.translated("RUSSIAN SLAVES") == "русские рабыни",
                "Russian slaves phrase translates both ways",
            )
            verify(
                Translation.translated("два слова") == "two words",
                "two Russian words receive English companion",
            )
            verify(
                Translation.translated("two words") == "два слова",
                "two English words receive Russian companion",
            )
        }
        println("PASS $checks Kotlin core checks; no Android or live-playback claims")
    }
}

private fun readSiteSpec(root: File, id: String): SiteSpec {
    val source =
        File(root, "Russian/$id/src/main/kotlin")
            .walkTopDown()
            .first { it.name.endsWith("Provider.kt") }
            .readText()
    return parseSiteSpec(id, source)
}

private fun parseSiteSpec(id: String, source: String): SiteSpec {
    fun field(name: String): String {
        val literal = "\"" + "(?:\\\\.|[^\"\\\\])*" + "\""
        val value =
            Regex("\\b$name\\s*=\\s*($literal(?:\\s*\\+\\s*$literal)*)")
                .find(source)
                ?.groupValues
                ?.get(1) ?: return ""
        return Regex(literal).findAll(value).joinToString("") {
            JSONTokener(it.value).nextValue().toString()
        }
    }
    return SiteSpec(
        id,
        field("title"),
        field("origin"),
        field("cards"),
        field("link"),
        field("titleSelector"),
        emptyList(),
        field("searchMode"),
        field("tagSelector"),
        field("descriptionSelector"),
        field("related"),
    )
}

private fun live(directory: File) {
    val access = JSONArray(File(directory, "access.json").readText())
    val details = JSONArray(File(directory, "details-access.json").readText())
    val root = File(System.getProperty("user.dir"))
    val report = JSONArray()
    for (i in 0 until access.length()) {
        val record = access.getJSONObject(i)
        val id = record.getString("site")
        val spec = readSiteSpec(root, id)
        val page =
            Jsoup.parse(File(directory, "pages/$id.html").readText(), record.getString("url"))
        val cards = Metadata.cards(page, spec)
        val info =
            (0 until details.length())
                .map { details.getJSONObject(it) }
                .first { it.getString("site") == id }
        val doc =
            Jsoup.parse(File(directory, "pages/$id-detail.html").readText(), info.getString("url"))
        val detail = Metadata.detail(doc, spec)
        verify(cards.isNotEmpty(), "live $id catalogue")
        verify(detail.title.isNotBlank(), "live $id title")
        verify(detail.duration.isNotBlank(), "live $id exact duration")
        verify(detail.tags.isNotEmpty(), "live $id tags")
        verify(detail.tags.none { it in listOf("ра", "для") }, "live $id no fragment tags")
        val item =
            JSONObject()
                .put("site", id)
                .put("cards", cards.size)
                .put("titleLength", detail.title.length)
                .put("descriptionLength", detail.description.length)
                .put("tags", detail.tags.size)
                .put("duration", detail.duration)
                .put("poster", detail.poster != null)
        report.put(item)
    }
    File(directory, "kotlin-metadata-results.json").writeText(report.toString(2))
    println(report.toString())
}

private fun searchLive(directory: File) {
    val records = JSONArray(File(directory, "search-access.json").readText())
    val root = File(System.getProperty("user.dir"))
    val report = JSONArray()
    val counts = mutableMapOf<String, Int>()
    val firstPages = mutableMapOf<String, Set<String>>()
    for (i in 0 until records.length()) {
        val record = records.getJSONObject(i)
        val id = record.getString("site")
        val spec = readSiteSpec(root, id)
        val page =
            Jsoup.parse(
                File(directory, "search/" + record.getString("file")).readText(),
                record.getString("url"),
            )
        page.attr("data-response-code", record.getInt("http").toString())
        val data =
            record.optJSONObject("data")?.let { item ->
                item.keys().asSequence().associateWith { item.getString(it) }
            }
        val request = PageRequest(record.getString("request"), data, true)
        val cards = Metadata.searchCards(page, spec, request)
        if (record.getString("kind") == "translated") firstPages[id] = cards.map { it.url }.toSet()
        if (record.getString("kind") == "translated-page2")
            verify(
                cards.isNotEmpty() && cards.any { it.url !in firstPages[id].orEmpty() },
                "$id second page has real additional results",
            )
        if (record.getString("kind") == "empty")
            verify(cards.isEmpty(), "$id empty query must not return trending")
        else counts[id] = (counts[id] ?: 0) + cards.size
        report.put(
            JSONObject()
                .put("site", id)
                .put("kind", record.getString("kind"))
                .put("cards", cards.size)
                .put("next", Pagination.next(page, request) != null)
                .put("nextUrl", Pagination.next(page, request)?.url.orEmpty())
                .put("http", record.getInt("http"))
        )
    }
    for ((id, count) in counts) verify(
        count > 0,
        "$id original + translated query has actual results",
    )
    File(directory, "kotlin-search-results.json").writeText(report.toString(2))
    println(report.toString())
}

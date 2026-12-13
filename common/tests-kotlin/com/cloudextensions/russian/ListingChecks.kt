package com.cloudextensions.russian

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

private const val SUGGESTION_COUNT = 46
private const val HEAVY_PAGE_SIZE = 24
private const val ROTATION_START = 3
private const val ROTATION_END = 26
private const val NEW_LIST_START = 23
private const val NEW_LIST_END = 50

internal object ListingChecks {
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
        val renamed =
            Jsoup.parse(
                """
            <a class=clip href="/video/501/"><h3>Studio - Journey of a Young Russian Visitor</h3><span>22:29</span></a>
            <a class=clip href="/video/502/"><h3>Other - Journey of a Russian Guest</h3><span>22:29</span></a>
            <a class=clip href="/video/503/"><h3>Other - Journey of a Russian Guest</h3><span>22:30</span></a>
            <a class=clip href="/video/504/"><h3>Independent other sample</h3><span>22:29</span></a>
        """,
                "https://hcbdsm.com/",
            )
        verify(
            Metadata.cards(renamed, hcSpec).map { it.url.substringAfter("/video/") } ==
                listOf("501/", "503/", "504/"),
            "hcBDSM detects renamed clips without merging on runtime alone",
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

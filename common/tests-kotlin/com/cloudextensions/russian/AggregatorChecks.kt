package com.cloudextensions.russian

import org.jsoup.Jsoup

private const val UNIQUE_ALIASES = 3
private const val TRAILER: Byte = 7
private const val PARTNER_PREFIX: Byte = 7
private const val FIRST_PREFIX: Byte = 3
private const val MIRROR_PREFIX: Byte = 4
private const val DIFFERENT_PREFIX: Byte = 5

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

internal object AggregatorChecks {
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

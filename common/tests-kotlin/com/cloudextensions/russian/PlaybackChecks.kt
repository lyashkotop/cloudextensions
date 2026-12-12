package com.cloudextensions.russian

import org.jsoup.Jsoup

private const val TWO_SECONDS_MS = 2000L
private const val LOW_RES = 400
private const val QHD = 1440
private const val UHD = 2160
private const val FULL_HD = 1080

private val seoSpec =
    SiteSpec("probe", "Probe", "https://example.org", ".card", "a", "h3", emptyList())

internal object PlaybackChecks {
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

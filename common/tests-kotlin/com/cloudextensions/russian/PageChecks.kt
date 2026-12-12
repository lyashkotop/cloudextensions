package com.cloudextensions.russian

import org.jsoup.Jsoup

private const val LONG_PAGE_COUNT = 120
private const val GRID_PAGE_COUNT = 24

internal object PageChecks {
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
        val path = "/get_file/17/0123456789abcdef0123456789abcdef1234/1000/1234_720p.mp4/?br=981"
        val license = "123456789123456"
        val expected = KvsUrls.decode("function/0/https://example.org$path", license)
        val player =
            Jsoup.parse(
                "<script>var player={license_code:'$license',video_alt_url2:'function/0/$path'," +
                    "video_alt_url2_text:'720p'}</script>",
                "https://example.org/videos/1234/",
            )
        verify(
            expected != null &&
                Playback.sources(player) == listOf(Playback.Source(expected, "720p")),
            "root-relative KVS quality links resolve on the video page origin",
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

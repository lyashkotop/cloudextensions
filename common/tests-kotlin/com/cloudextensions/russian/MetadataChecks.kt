package com.cloudextensions.russian

import org.jsoup.Jsoup

private const val TITLE_REPEATS = 3
private const val TITLE_PREFIX = 127
private const val TRUNCATED_TITLE = 64

internal object MetadataChecks {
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
        verify(
            "отшлепал" in Translation.catalogueAliases(spankingAliases, "Poebon") &&
                Translation.catalogueAliases(spankingAliases, "PornVideos") == spankingAliases &&
                Translation.catalogueAliases(emptySet(), "Domashka").isEmpty(),
            "extra Russian variants stay scoped to matching catalogues and genres",
        )
        verify(
            listOf("отшлепали", "шлепают", "порки", "порет", "whipped").all(Translation::matchesSpankingWord) &&
                listOf("порется", "подборка", "порка123").none(Translation::matchesSpankingWord),
            "catalogue genre forms require whole words",
        )
        verify(
            listOf("Порка ремешком", "Бьёт по рукам ремнём", "Spanking lesson")
                .all(Translation::matchesSpankingTitle) &&
                listOf("Новая подборка", "Гость в отпуске", "Кожаный ремень")
                    .none(Translation::matchesSpankingTitle),
            "spanking titles need explicit evidence beyond a category or object",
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
            Translation.catalogueText("Попалась") == Translation.catalogueText("попались") &&
                Translation.catalogueText("попался") == Translation.catalogueText("попалось") &&
                Translation.catalogueText("попаласьбы") == "попаласьбы",
            "Catalogue matching keeps complete reflexive past verbs together",
        )
        verify(
            Translation.searchForms(" Русская ", "RoughXXXTube") == setOf("русские", "russian") &&
                Translation.searchForms("русская", "Perdol").isEmpty() &&
                Translation.searchForms("русская речь", "RoughXXXTube").isEmpty(),
            "RoughXXXTube expands the standalone adjective only",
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

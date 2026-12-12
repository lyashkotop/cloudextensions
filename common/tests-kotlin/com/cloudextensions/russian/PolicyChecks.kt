package com.cloudextensions.russian

import org.jsoup.Jsoup

private const val TIME_LIMIT_NS = 2_000_000_000L
private const val TIMEOUT_MS = 30L
private const val SLOW_REQUEST_MS = 3000L

internal object PolicyChecks {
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
    }
}

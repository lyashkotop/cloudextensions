package com.cloudextensions.russian

import org.jsoup.Jsoup

internal const val HD = 720

internal val hcSpec =
    SiteSpec("HcBDSMX", "hcBDSM", "https://hcbdsm.com", ".clip", "a", "h3", emptyList())

internal val spec =
    SiteSpec(
        "Test",
        "Test",
        "https://example.org",
        ".card",
        "a[href]",
        ".title",
        listOf(Section("Latest", "/")),
    )

internal val listing =
    Jsoup.parse(
        """<div class=card><a href='/video/1/' title='A complete original title'><img """ +
            """src='data:image/gif;base64,x' data-original='/poster.jpg'><span class=title>A """ +
            """complete…</span></a><span class=duration>02:03</span></div><div class=card><a href='/""" +
            """video/1/' title='duplicate'>duplicate</a></div><div class=card><a href='/video/2/' """ +
            """title='gay'>blocked</a></div>""",
        "https://example.org/",
    )

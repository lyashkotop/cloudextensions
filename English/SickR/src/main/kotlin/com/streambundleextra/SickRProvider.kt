package com.streambundleextra

import com.cloudextensions.russian.Network
import com.cloudextensions.russian.PageRequest
import com.cloudextensions.russian.RussianProvider
import com.cloudextensions.russian.Section
import com.cloudextensions.russian.SiteSpec
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

class SickRProvider :
    RussianProvider(
        SiteSpec(
            id = "SickR",
            title = "SICK-R",
            origin = "https://sick-r.com",
            cards = ".listing__item.item-video",
            link = "a[href]",
            titleSelector = ".title, .listing__item-title",
            searchContainer = ".listing__content",
            tagSelector = ".info-wrapper .info-tag",
            descriptionSelector = ".info-row:has(.info-title:matchesOwn(Description)) .info-value",
            sections = listOf(Section("Latest", "/"), Section("Popular", "/most-popular/")),
        )
    ) {
    override var lang = "en"
    override val requiresSearchReview = true

    override suspend fun searchRequest(term: String): PageRequest =
        PageRequest(
            mainUrl
                .toHttpUrl()
                .newBuilder()
                .encodedPath("/ru/search/")
                .addQueryParameter("q", term)
                .build()
                .toString()
        )

    override fun isSearchResult(document: Document, route: PageRequest): Boolean {
        val actual = document.baseUri().toHttpUrlOrNull() ?: return false
        return actual.host == mainUrl.toHttpUrl().host &&
            actual.encodedPath.startsWith("/ru/search/")
    }

    override suspend fun page(request: PageRequest): Document =
        super.page(
            request.copy(
                headers =
                    request.headers +
                        mapOf(
                            "Cookie" to "kt_lang=ru",
                            "Accept-Language" to Network.RUSSIAN_LANGUAGE,
                        )
            )
        )
}

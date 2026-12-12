package com.example.websites

import com.cloudextensions.russian.Network
import com.cloudextensions.russian.PageRequest
import com.cloudextensions.russian.Playback
import com.cloudextensions.russian.RussianProvider
import com.cloudextensions.russian.Section
import com.cloudextensions.russian.SiteSpec
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.newExtractorLink
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

class VpoiskProvider :
    RussianProvider(
        SiteSpec(
            id = "Vpoisk",
            title = "Vpoisk",
            origin = "https://m.vpoisk.xyz",
            cards = ".tuba",
            link = "a.title[href]",
            titleSelector = ".title",
            searchMode = "get",
            tagSelector = ".video_tags a",
            descriptionSelector = "",
            related = ".videos",
            sections =
                listOf(
                    Section("Новинки", "/new/"),
                    Section("Популярное", "/best/"),
                    Section("HD Порно", "/cat/HD%20%D0%9F%D0%BE%D1%80%D0%BD%D0%BE/"),
                    Section("Азиатки", "/cat/%D0%90%D0%B7%D0%B8%D0%B0%D1%82%D0%BA%D0%B8/"),
                    Section(
                        "Анальный секс",
                        "/cat/%D0%90%D0%BD%D0%B0%D0%BB%D1%8C%D0%BD%D1%8B%D0%B9%20%D1%81%D0%B5%D0%BA%D1%81/",
                    ),
                    Section("Арабское", "/cat/%D0%90%D1%80%D0%B0%D0%B1%D1%81%D0%BA%D0%BE%D0%B5/"),
                    Section("БДСМ", "/cat/%D0%91%D0%94%D0%A1%D0%9C/"),
                    Section(
                        "Бисексуалы",
                        "/cat/%D0%91%D0%B8%D1%81%D0%B5%D0%BA%D1%81%D1%83%D0%B0%D0%BB%D1%8B/",
                    ),
                    Section(
                        "Блондинки",
                        "/cat/%D0%91%D0%BB%D0%BE%D0%BD%D0%B4%D0%B8%D0%BD%D0%BA%D0%B8/",
                    ),
                    Section(
                        "Большая грудь",
                        "/cat/%D0%91%D0%BE%D0%BB%D1%8C%D1%88%D0%B0%D1%8F%20%D0%B3%D1%80%D1%83%D0%B4%D1%8C/",
                    ),
                    Section(
                        "Большие члены",
                        "/cat/%D0%91%D0%BE%D0%BB%D1%8C%D1%88%D0%B8%D0%B5%20%D1%87%D0%BB%D0%B5%D0%BD%D1%8B/",
                    ),
                    Section(
                        "Бразильское",
                        "/cat/%D0%91%D1%80%D0%B0%D0%B7%D0%B8%D0%BB%D1%8C%D1%81%D0%BA%D0%BE%D0%B5/",
                    ),
                    Section(
                        "Британское",
                        "/cat/%D0%91%D1%80%D0%B8%D1%82%D0%B0%D0%BD%D1%81%D0%BA%D0%BE%D0%B5/",
                    ),
                    Section("Брызги", "/cat/%D0%91%D1%80%D1%8B%D0%B7%D0%B3%D0%B8/"),
                    Section("Брюнетки", "/cat/%D0%91%D1%80%D1%8E%D0%BD%D0%B5%D1%82%D0%BA%D0%B8/"),
                    Section("Буккаке", "/cat/%D0%91%D1%83%D0%BA%D0%BA%D0%B0%D0%BA%D0%B5/"),
                    Section("В общаге", "/cat/%D0%92%20%D0%BE%D0%B1%D1%89%D0%B0%D0%B3%D0%B5/"),
                    Section(
                        "Веб-камера",
                        "/cat/%D0%92%D0%B5%D0%B1-%D0%BA%D0%B0%D0%BC%D0%B5%D1%80%D0%B0/",
                    ),
                    Section(
                        "Вечеринки",
                        "/cat/%D0%92%D0%B5%D1%87%D0%B5%D1%80%D0%B8%D0%BD%D0%BA%D0%B8/",
                    ),
                    Section(
                        "Групповуха",
                        "/cat/%D0%93%D1%80%D1%83%D0%BF%D0%BF%D0%BE%D0%B2%D1%83%D1%85%D0%B0/",
                    ),
                    Section(
                        "Двойное проникновение",
                        "/cat/%D0%94%D0%B2%D0%BE%D0%B9%D0%BD%D0%BE%D0%B5" +
                            "%20%D0%BF%D1%80%D0%BE%D0%BD%D0%B8%D0%BA%D0%BD%D0%BE%D0%B2%D0%B5%D0%BD%D0%B8%D0%B5/",
                    ),
                    Section(
                        "Девушки (соло)",
                        "/cat/%D0%94%D0%B5%D0%B2%D1%83%D1%88%D0%BA%D0%B8%20(%D1%81%D0%BE%D0%BB%D0%BE)/",
                    ),
                    Section("Домашнее", "/cat/%D0%94%D0%BE%D0%BC%D0%B0%D1%88%D0%BD%D0%B5%D0%B5/"),
                    Section(
                        "Европейцы",
                        "/cat/%D0%95%D0%B2%D1%80%D0%BE%D0%BF%D0%B5%D0%B9%D1%86%D1%8B/",
                    ),
                    Section(
                        "Женский оргазм",
                        "/cat/%D0%96%D0%B5%D0%BD%D1%81%D0%BA%D0%B8%D0%B9%20%D0%BE%D1%80%D0%B3%D0%B0%D0%B7%D0%BC/",
                    ),
                    Section(
                        "Жесткий секс",
                        "/cat/%D0%96%D0%B5%D1%81%D1%82%D0%BA%D0%B8%D0%B9%20%D1%81%D0%B5%D0%BA%D1%81/",
                    ),
                    Section("Звезды", "/cat/%D0%97%D0%B2%D0%B5%D0%B7%D0%B4%D1%8B/"),
                    Section(
                        "Золотой дождь",
                        "/cat/%D0%97%D0%BE%D0%BB%D0%BE%D1%82%D0%BE%D0%B9%20%D0%B4%D0%BE%D0%B6%D0%B4%D1%8C/",
                    ),
                    Section("Зрелые", "/cat/%D0%97%D1%80%D0%B5%D0%BB%D1%8B%D0%B5/"),
                    Section("Игрушки", "/cat/%D0%98%D0%B3%D1%80%D1%83%D1%88%D0%BA%D0%B8/"),
                    Section(
                        "Измена мужу",
                        "/cat/%D0%98%D0%B7%D0%BC%D0%B5%D0%BD%D0%B0%20%D0%BC%D1%83%D0%B6%D1%83/",
                    ),
                    Section(
                        "Индийское",
                        "/cat/%D0%98%D0%BD%D0%B4%D0%B8%D0%B9%D1%81%D0%BA%D0%BE%D0%B5/",
                    ),
                    Section(
                        "Итальянское",
                        "/cat/%D0%98%D1%82%D0%B0%D0%BB%D1%8C%D1%8F%D0%BD%D1%81%D0%BA%D0%BE%D0%B5/",
                    ),
                    Section("Кастинги", "/cat/%D0%9A%D0%B0%D1%81%D1%82%D0%B8%D0%BD%D0%B3%D0%B8/"),
                    Section("Кончают", "/cat/%D0%9A%D0%BE%D0%BD%D1%87%D0%B0%D1%8E%D1%82/"),
                    Section(
                        "Корейское",
                        "/cat/%D0%9A%D0%BE%D1%80%D0%B5%D0%B9%D1%81%D0%BA%D0%BE%D0%B5/",
                    ),
                    Section("Косплей", "/cat/%D0%9A%D0%BE%D1%81%D0%BF%D0%BB%D0%B5%D0%B9/"),
                    Section("Красотки", "/cat/%D0%9A%D1%80%D0%B0%D1%81%D0%BE%D1%82%D0%BA%D0%B8/"),
                    Section("Кремпай", "/cat/%D0%9A%D1%80%D0%B5%D0%BC%D0%BF%D0%B0%D0%B9/"),
                    Section(
                        "Лесбиянки",
                        "/cat/%D0%9B%D0%B5%D1%81%D0%B1%D0%B8%D1%8F%D0%BD%D0%BA%D0%B8/",
                    ),
                    Section(
                        "Маленькая грудь",
                        "/cat/%D0%9C%D0%B0%D0%BB%D0%B5%D0%BD%D1%8C%D0%BA%D0%B0%D1%8F%20%D0%B3%D1%80%D1%83%D0%B4%D1%8C/",
                    ),
                    Section("Мамочки", "/cat/%D0%9C%D0%B0%D0%BC%D0%BE%D1%87%D0%BA%D0%B8/"),
                    Section("Массаж", "/cat/%D0%9C%D0%B0%D1%81%D1%81%D0%B0%D0%B6/"),
                    Section(
                        "Мастурбация",
                        "/cat/%D0%9C%D0%B0%D1%81%D1%82%D1%83%D1%80%D0%B1%D0%B0%D1%86%D0%B8%D1%8F/",
                    ),
                    Section(
                        "Межрассовый Секс",
                        "/cat/%D0%9C%D0%B5%D0%B6%D1%80%D0%B0%D1%81%D1%81%D0%BE%D0%B2%D1%8B%D0%B9" +
                            "%20%D0%A1%D0%B5%D0%BA%D1%81/",
                    ),
                    Section("Минет", "/cat/%D0%9C%D0%B8%D0%BD%D0%B5%D1%82/"),
                    Section("Молодые", "/cat/%D0%9C%D0%BE%D0%BB%D0%BE%D0%B4%D1%8B%D0%B5/"),
                    Section("Мулаты", "/cat/%D0%9C%D1%83%D0%BB%D0%B0%D1%82%D1%8B/"),
                    Section("Мультики", "/cat/%D0%9C%D1%83%D0%BB%D1%8C%D1%82%D0%B8%D0%BA%D0%B8/"),
                    Section("На улице", "/cat/%D0%9D%D0%B0%20%D1%83%D0%BB%D0%B8%D1%86%D0%B5/"),
                    Section("Ноги", "/cat/%D0%9D%D0%BE%D0%B3%D0%B8/"),
                    Section("Няни", "/cat/%D0%9D%D1%8F%D0%BD%D0%B8/"),
                    Section("Оргии", "/cat/%D0%9E%D1%80%D0%B3%D0%B8%D0%B8/"),
                    Section("Пальцами", "/cat/%D0%9F%D0%B0%D0%BB%D1%8C%D1%86%D0%B0%D0%BC%D0%B8/"),
                    Section("Пародия", "/cat/%D0%9F%D0%B0%D1%80%D0%BE%D0%B4%D0%B8%D1%8F/"),
                    Section(
                        "Пенсионеры",
                        "/cat/%D0%9F%D0%B5%D0%BD%D1%81%D0%B8%D0%BE%D0%BD%D0%B5%D1%80%D1%8B/",
                    ),
                    Section("Попки", "/cat/%D0%9F%D0%BE%D0%BF%D0%BA%D0%B8/"),
                    Section("Порно", "/cat/%D0%9F%D0%BE%D1%80%D0%BD%D0%BE/"),
                    Section(
                        "Порнозвезды",
                        "/cat/%D0%9F%D0%BE%D1%80%D0%BD%D0%BE%D0%B7%D0%B2%D0%B5%D0%B7%D0%B4%D1%8B/",
                    ),
                    Section("Приколы", "/cat/%D0%9F%D1%80%D0%B8%D0%BA%D0%BE%D0%BB%D1%8B/"),
                    Section("Ретро", "/cat/%D0%A0%D0%B5%D1%82%D1%80%D0%BE/"),
                    Section(
                        "Ролевые Игры",
                        "/cat/%D0%A0%D0%BE%D0%BB%D0%B5%D0%B2%D1%8B%D0%B5%20%D0%98%D0%B3%D1%80%D1%8B/",
                    ),
                    Section("Русское", "/cat/%D0%A0%D1%83%D1%81%D1%81%D0%BA%D0%BE%D0%B5/"),
                    Section("Рыжие", "/cat/%D0%A0%D1%8B%D0%B6%D0%B8%D0%B5/"),
                    Section(
                        "Секс втроем",
                        "/cat/%D0%A1%D0%B5%D0%BA%D1%81%20%D0%B2%D1%82%D1%80%D0%BE%D0%B5%D0%BC/",
                    ),
                    Section("Сквирт", "/cat/%D0%A1%D0%BA%D0%B2%D0%B8%D1%80%D1%82/"),
                    Section("Страпон", "/cat/%D0%A1%D1%82%D1%80%D0%B0%D0%BF%D0%BE%D0%BD/"),
                    Section("Стриптиз", "/cat/%D0%A1%D1%82%D1%80%D0%B8%D0%BF%D1%82%D0%B8%D0%B7/"),
                    Section(
                        "Татуированные Женщины",
                        "/cat/%D0%A2%D0%B0%D1%82%D1%83%D0%B8%D1%80%D0%BE%D0%B2%D0%B0%D0%BD%D0%BD%D1%8B%D0%B5" +
                            "%20%D0%96%D0%B5%D0%BD%D1%89%D0%B8%D0%BD%D1%8B/",
                    ),
                    Section(
                        "Толстушки",
                        "/cat/%D0%A2%D0%BE%D0%BB%D1%81%D1%82%D1%83%D1%88%D0%BA%D0%B8/",
                    ),
                    Section(
                        "Трансвеститы",
                        "/cat/%D0%A2%D1%80%D0%B0%D0%BD%D1%81%D0%B2%D0%B5%D1%81%D1%82%D0%B8%D1%82%D1%8B/",
                    ),
                    Section("Фетиш", "/cat/%D0%A4%D0%B5%D1%82%D0%B8%D1%88/"),
                    Section("Фистинг", "/cat/%D0%A4%D0%B8%D1%81%D1%82%D0%B8%D0%BD%D0%B3/"),
                    Section("Японцы", "/cat/%D0%AF%D0%BF%D0%BE%D0%BD%D1%86%D1%8B/"),
                ),
        )
    ) {
    override val requiresListingReview = true

    override suspend fun searchRequest(term: String): PageRequest =
        PageRequest(
            mainUrl
                .toHttpUrl()
                .newBuilder()
                .encodedPath("/search/")
                .addQueryParameter("q", term)
                .build()
                .toString()
        )

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val document = page(PageRequest(data))
        val pageUrl =
            document.baseUri().toHttpUrlOrNull()
                ?: throw ErrorLoadingException("Некорректный адрес Vpoisk")
        val videoId =
            pageUrl.pathSegments.lastOrNull { it.isNotBlank() }?.toLongOrNull()
                ?: throw ErrorLoadingException("Vpoisk не указал ID видео")
        val sources =
            document
                .select("#v_preview video#player_a[src], #v_preview video#player_a source[src]")
                .mapNotNull { pageUrl.resolve(it.attr("src")) }
                .filter {
                    it.isHttps &&
                        it.host == "cdn.vpoisk.tv" &&
                        it.pathSegments.last() == "$videoId.mp4"
                }
                .distinct()
        var found = false
        for (source in sources) {
            val stream = source.toString()
            val link =
                newExtractorLink(name, name, stream, Playback.streamType(stream)) {
                    referer = pageUrl.toString()
                    headers = Network.headers(referer)
                }
            if (Playback.checkDirectLink(link) == true) {
                callback(link)
                found = true
            }
        }
        if (!found) throw ErrorLoadingException("Vpoisk не отдал поток выбранного видео")
        return true
    }
}

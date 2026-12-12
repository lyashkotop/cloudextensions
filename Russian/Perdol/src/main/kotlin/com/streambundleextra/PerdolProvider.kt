package com.streambundleextra

import com.cloudextensions.russian.PageRequest
import com.cloudextensions.russian.RussianProvider
import com.cloudextensions.russian.Section
import com.cloudextensions.russian.SiteSpec
import com.cloudextensions.russian.VideoDetail
import com.lagradost.cloudstream3.ErrorLoadingException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.nodes.Document

private val promoTitle =
    Regex(
        """^[\s\p{Z}]*лучшие[\s\p{Z}]+модели""" +
            """(?:[^\p{L}\p{N}]+miss[\s\p{Z}]+russian[\s\p{Z}]+night\b.*)?[!.…\s\p{Z}]*$""",
        RegexOption.IGNORE_CASE,
    )
private const val VIDEO_CARDS = "a.card[data-ajax=video][href]:has(.card__title)"

class PerdolProvider :
    RussianProvider(
        SiteSpec(
            id = "Perdol",
            title = "Perdol.net",
            origin = "https://b.perdol.net",
            cards = VIDEO_CARDS,
            link = "a[href]",
            titleSelector = ".card__title",
            searchMode = "path",
            searchContainer =
                "main .cards[data-block-id=list_videos_common_videos_list]:has(h1:contains(Результаты поиска))",
            tagSelector =
                ".trailer__col .btn-group a[href*=/categor], .trailer__col .btn-group a[href*=/tag]",
            descriptionSelector = "",
            related = "#list_videos_related_videos",
            sections =
                listOf(
                    Section("Новинки", "/"),
                    Section("Анал 892", "/categories/anal/"),
                    Section("БДСМ 381", "/categories/bdsm/"),
                    Section("Брат и сестра 39", "/categories/brat-i-sestra/"),
                    Section("Групповуха 933", "/categories/gruppovuha/"),
                    Section("Домашнее 623", "/categories/domashnee/"),
                    Section("Женская мастурбация 673", "/categories/jenskaya-masturbaciya/"),
                    Section("Зрелые женщины 1049", "/categories/zrelye-jenshchiny/"),
                    Section("Зрелые мужчины 308", "/categories/zrelye-mujchiny/"),
                    Section("Кастинг 319", "/categories/kasting/"),
                    Section("Куколд и сексвайф 163", "/categories/kukold-i-seksvayf/"),
                    Section("Лесби 665", "/categories/les/"),
                    Section("Массаж 163", "/categories/massaj/"),
                    Section("Мать и сын 146", "/categories/mat-i-syn/"),
                    Section("Молодые 1376", "/categories/molodye/"),
                    Section("Папа и дочь 85", "/categories/papa-i-doch/"),
                    Section("Пикап 258", "/categories/pikap/"),
                    Section("Писающие 264", "/categories/pisayushchie/"),
                    Section("По принуждению 394", "/categories/po-prinujdeniyu/"),
                    Section("Полнометражные 126", "/categories/polnometrajnye/"),
                    Section("Пьяные 313", "/categories/pyanye/"),
                    Section("с WEB камер 441", "/categories/s-web-kamer/"),
                    Section("Семейные оргии 59", "/categories/semeynye-orgii/"),
                    Section("Скрытая камера 254", "/categories/skrytaya-kamera/"),
                    Section("У гинеколога 225", "/categories/u-ginekologa/"),
                    Section("Фистинг 190", "/categories/fisting/"),
                    Section("Фут фетиш 186", "/categories/fut-fetish/"),
                    Section("Эротика 476", "/categories/erotika/"),
                ),
        )
    ) {
    override val requiresListingReview = true

    override suspend fun page(request: PageRequest): Document {
        val document = super.page(request)
        val invalidCards =
            document.select(VIDEO_CARDS).filter { card ->
                val url = card.absUrl("href").toHttpUrlOrNull()
                val path = url?.pathSegments.orEmpty()
                val localVideo =
                    url != null &&
                        (url.host == "perdol.net" || url.host.endsWith(".perdol.net")) &&
                        path.firstOrNull() == "videos" &&
                        path.getOrNull(1)?.toLongOrNull() != null
                !localVideo ||
                    promoTitle.matches(card.attr("title")) ||
                    promoTitle.matches(card.selectFirst(".card__title")?.text().orEmpty())
            }
        // Network caches documents. Only mutate a copy, and only on pages with rejected cards.
        if (invalidCards.isEmpty()) return document
        val rejected = invalidCards.toHashSet()
        val accepted = document.select(VIDEO_CARDS).map { it !in rejected }
        return document.clone().apply {
            select(VIDEO_CARDS).forEachIndexed { index, card ->
                if (!accepted[index]) card.remove()
            }
        }
    }

    override fun readMetadata(document: Document): VideoDetail {
        val detail = super.readMetadata(document)
        if (promoTitle.matches(detail.title))
            throw ErrorLoadingException("Видео скрыто фильтром категорий")
        return detail
    }
}

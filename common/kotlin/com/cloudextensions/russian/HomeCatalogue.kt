package com.cloudextensions.russian

import com.lagradost.cloudstream3.MainPageData

/**
 * Published category links, plus native search shelves for sources without a usable category index.
 */
internal object HomeCatalogue {
    private const val MAX_ROWS = 14
    private const val SEARCH_PREFIX = "home-search:"
    private val preserved = setOf("Domashka", "BdsmPorn", "NoodleMagazine")
    private val congested =
        setOf(
            "Ebalka",
            "XHamster",
            "SickR",
            "PornVideos",
            "Beeg",
            "BDSMStreak",
            "HcBDSMX",
            "EPorner",
            "TubeSafari",
            "RoughXXXTube",
            "TubeBDSM",
            "ProstoPorno",
            "Perdol",
        )
    private val existing =
        setOf("Ebalka", "Huyamba", "Perdol", "Semyana", "Strip2", "Vpoisk", "TubeSafari")
    private val openingRow =
        mapOf(
            "BoundHub" to "Amateur Bondage",
            "DarknessPorn" to "Amateur BDSM",
            "EPorner" to "Amateur",
            "HcBDSMX" to "Homemade",
            "HeavyR" to "Lesbian",
            "HurtSex" to "Vintage",
            "Huyamba" to "Ретро порно фильмы",
            "PornoMoloko" to "Домашнее",
            "PornoRussia" to "Домашнее",
            "Perdol" to "Домашнее 623",
            "PornVideos" to "Anal",
            "RoughXXXTube" to "БДСМ",
            "SickJunk" to "BDSM",
            "Strip2" to "Месяц",
            "ThisVid" to "Amateur",
            "TubeSafari" to "Latex",
            "TubeBDSM" to "Amateur",
            "Vpoisk" to "Лесбиянки",
            "XHamster" to "Новинки",
            "Xnxx" to "Amateur",
        )
    private val preferred =
        mapOf(
            "Ebalka" to
                listOf(
                    "Жена и муж",
                    "В бане и сауне",
                    "Подборка нарезок видео",
                    "В свадебном платье",
                    "Женская измена",
                    "Босс и секретарша",
                    "Зрелые лесби с молодыми",
                    "Зрелая с молодым",
                    "Свингеры",
                    "Двойное проникновение",
                    "Порно с китаянками",
                    "Кап Даг",
                    "МЖМ",
                ),
            "Huyamba" to
                listOf(
                    "Домашнее порно видео",
                    "БДСМ, доминирование, Садо Мазо",
                    "Русское порно",
                    "Полнометражные порно фильмы",
                    "Эротические фильмы",
                    "Русские порно фильмы",
                    "Порно пародии",
                    "Ретро порно фильмы",
                    "Классика, любовь, поцелуи, эротика",
                    "Сексуальные девушки",
                    "Азиатки",
                    "Секс игрушки",
                ),
            "Vpoisk" to
                listOf(
                    "Домашнее",
                    "БДСМ",
                    "Русское",
                    "Лесбиянки",
                    "Массаж",
                    "Ролевые Игры",
                    "На улице",
                ),
            "TubeSafari" to
                listOf(
                    "Real Homemade",
                    "Amateur Couple",
                    "Bdsm",
                    "Massage",
                    "Lesbian",
                    "Latex",
                    "Fetish",
                ),
        )
    private val absoluteRoutes = setOf("EPorner", "HeavyR", "XRares")
    private val categories by lazy {
        mapOf(
            "ProstoPorno" to
                searches(
                    "Домашнее",
                    "БДСМ",
                    "Пары",
                    "Массаж",
                    "Модели",
                    "Ретро",
                    "Лесбиянки",
                    "Фетиш",
                    "Душ",
                    "Ролевые игры",
                ),
            "RoughXXXTube" to
                routes(
                    "/ru/category/",
                    "/latest/1/",
                    "117637202/Homemade" to "Домашнее",
                    "112263250/BDSM" to "БДСМ",
                    "118554706/Lesbian" to "Лесбиянки",
                    "118947922/Massage" to "Массаж",
                    "115671122/Fetish" to "Фетиш",
                    "118423634/Latex" to "Латекс",
                    "121438290/Shower" to "Душ",
                    "123863122/Vintage" to "Ретро",
                    "121765970/Spanking" to "Порка",
                    "122355794/Stockings" to "Чулки",
                ),
            "XHamster" to
                routes(
                    "/categories/",
                    "",
                    "homemade" to "Домашнее",
                    "amateur" to "Любительское",
                    "bdsm" to "БДСМ",
                    "massage" to "Массаж",
                    "lesbian" to "Лесбиянки",
                    "mature" to "Зрелые",
                    "anal" to "Анал",
                    "pov" to "От первого лица",
                    "outdoor" to "На улице",
                    "vintage" to "Ретро",
                    "cosplay" to "Косплей",
                    "asian" to "Азиатки",
                ),
            "PornoMoloko" to
                routes(
                    "/",
                    "/",
                    "porno-massazh" to "Массаж",
                    "porno-lesbi" to "Лесбиянки",
                    "analnoe-porno" to "Анал",
                    "pary" to "Пары",
                    "porno-orgazm" to "Оргазм",
                    "porno-zrelyh" to "Зрелые",
                    "golye-na-ulice" to "На улице",
                    "gruppovoe-porno" to "Групповое",
                ),
            "PornoRussia" to
                routes(
                    "/c/",
                    ".html",
                    "massazh" to "Массаж",
                    "retro" to "Ретро",
                    "dush" to "Душ",
                    "krasivoe" to "Красивое",
                    "chulki" to "Чулки",
                    "ot-pervoko-lica" to "От первого лица",
                    "plyaz" to "На пляже",
                    "striptiz" to "Стриптиз",
                ),
            "BDSMStreak" to
                routes(
                    "/c/",
                    "",
                    "bondage" to "Bondage",
                    "homemade" to "Homemade",
                    "spanking" to "Spanking",
                    "lesbian-bdsm" to "Lesbian",
                    "latex-rubber-bizarre" to "Latex",
                    "outdoor-bdsm" to "Outdoor",
                    "vintage-bdsm" to "Vintage",
                    "german-bdsm" to "German",
                    "anal" to "Anal",
                    "vanilla" to "Vanilla",
                    "training" to "Training",
                ),
            "BDSMX" to
                searches(
                    "Bondage",
                    "Latex",
                    "Spanking",
                    "Leather",
                    "Lesbian",
                    "Rope",
                    "Stockings",
                    "Massage",
                    "Costume",
                    "Vintage",
                    "Amateur",
                    "Uniform",
                ),
            "Beeg" to
                routes(
                    "tube/",
                    "/",
                    "amateur" to "Amateur",
                    "lesbian" to "Lesbian",
                    "vintage" to "Vintage",
                    "pov" to "POV",
                    "outdoor" to "Outdoor",
                    "cosplay" to "Cosplay",
                    "uniform" to "Uniform",
                    "fetish" to "Fetish",
                    "solo-girl" to "Solo",
                    "sensual" to "Sensual",
                ),
            "BoundHub" to
                routes(
                    "/categories/",
                    "/",
                    "classic-bondage" to "Classic Bondage",
                    "amateur-bondage" to "Amateur Bondage",
                    "retro-bondage" to "Retro Bondage",
                    "latex" to "Latex",
                    "rubber" to "Rubber",
                    "nylon" to "Nylon",
                    "boots" to "Boots",
                    "leather" to "Leather",
                    "costumes" to "Costumes",
                    "self-bondage" to "Self Bondage",
                    "lezdom" to "Lesbian Bondage",
                ),
            "DarknessPorn" to
                routes(
                    "/tag/",
                    "/",
                    "101-homemade" to "Homemade",
                    "426-amateur" to "Amateur",
                    "8947-amateur-bdsm" to "Amateur BDSM",
                    "48185-amateur-bdsm-couple" to "BDSM Couples",
                    "3916-amateur-anal" to "Amateur Anal",
                    "103387-all-massage" to "Massage",
                    "22-amateur-couple" to "Amateur Couples",
                    "17050-amateur-anal-orgasm" to "Orgasm",
                    "36237-amateur-anal-pov" to "POV",
                    "32838-alternative-amateur" to "Alternative",
                ),
            "EPorner" to
                routes(
                    "/cat/",
                    "/",
                    "amateur" to "Amateur",
                    "homemade" to "Homemade",
                    "bondage" to "Bondage",
                    "bdsm" to "BDSM",
                    "massage" to "Massage",
                    "vintage" to "Vintage",
                    "cosplay" to "Cosplay",
                    "lingerie" to "Lingerie",
                    "outdoor" to "Outdoor",
                    "uniform" to "Uniform",
                ),
            "HcBDSMX" to
                routes(
                    "/categories/",
                    "/",
                    "amateur" to "Amateur",
                    "spanking" to "Spanking",
                    "bondage" to "Bondage",
                    "homemade" to "Homemade",
                    "latex" to "Latex",
                    "vintage" to "Vintage",
                    "outdoor" to "Outdoor",
                    "pov" to "POV",
                    "couple" to "Couples",
                    "lingerie" to "Lingerie",
                    "solo" to "Solo",
                ),
            "HeavyR" to
                routes(
                    "/free_porn/",
                    ".html",
                    "lesbian" to "Lesbian",
                    "milf" to "MILF",
                    "hardcore" to "Hardcore",
                    "fisting" to "Fisting",
                ),
            "HurtSex" to
                routes(
                    "/tag/",
                    "",
                    "amateur" to "Amateur",
                    "homemade" to "Homemade",
                    "bondage" to "Bondage",
                    "massage" to "Massage",
                    "anal" to "Anal",
                    "mature" to "Mature",
                    "outdoor" to "Outdoor",
                    "ropes" to "Rope",
                    "vintage" to "Vintage",
                    "blonde" to "Blonde",
                ),
            "Pervertium" to
                routes(
                    "/categories/",
                    "/",
                    "amateur" to "Amateur",
                    "lesbian" to "Lesbian",
                    "outdoor" to "Outdoor",
                    "fetish" to "Fetish",
                    "bdsm" to "BDSM",
                    "dildos-toys" to "Toys",
                    "anal" to "Anal",
                    "mature" to "Mature",
                    "compilations" to "Compilations",
                    "german" to "German",
                ),
            "PornVideos" to
                routes(
                    "/category/",
                    "",
                    "Amateur" to "Amateur",
                    "Homemade" to "Homemade",
                    "Lesbians" to "Lesbians",
                    "Massage" to "Massage",
                    "Vintage" to "Vintage",
                    "Uniform" to "Uniform",
                    "Anal" to "Anal",
                    "Mature" to "Mature",
                    "Brazilian" to "Brazilian",
                    "Asian" to "Asian",
                ),
            "PunishWorld" to
                routes(
                    "/tag/",
                    "/",
                    "5-amateur" to "Amateur",
                    "110262-amateur-and-homemade" to "Homemade",
                    "6688-amateur-bdsm" to "Amateur BDSM",
                    "39607-amateur-bdsm-couple" to "BDSM Couples",
                    "10163-amateur-anal-pov" to "POV",
                    "112814-all-massage" to "Massage",
                    "110379-all-fetish" to "Fetish",
                    "latex-catsuit" to "Latex",
                    "2625-amateur-anal-orgasm" to "Orgasm",
                    "16126-amateur-asian" to "Asian",
                ),
            "SickJunk" to
                routes(
                    "/category/",
                    "/",
                    "lesbian" to "Lesbian",
                    "bdsm" to "BDSM",
                    "anal" to "Anal",
                    "milf" to "MILF",
                    "orgasm" to "Orgasm",
                    "cam" to "Cam",
                    "squirt" to "Squirt",
                    "asian" to "Asian",
                    "threesome" to "Threesome",
                    "swinger" to "Swinger",
                ),
            "SickR" to
                routes(
                    "/categories/",
                    "/",
                    "homemade" to "Homemade",
                    "bondage" to "Bondage",
                    "amateur" to "Amateur",
                    "bdsm" to "BDSM",
                    "lesbian" to "Lesbian",
                    "vintage" to "Vintage",
                    "couple" to "Couples",
                    "role-play" to "Role Play",
                    "pov" to "POV",
                    "spanking" to "Spanking",
                ),
            "ThisVid" to
                routes(
                    "/categories/",
                    "/",
                    "amateurs" to "Amateur",
                    "lesbian" to "Lesbian",
                    "bdsm" to "BDSM",
                    "fetish" to "Fetish",
                    "girlfriends" to "Girlfriends",
                    "anal" to "Anal",
                    "mature" to "Mature",
                    "asian" to "Asian",
                    "latina" to "Latina",
                    "squirting" to "Squirting",
                ),
            "TubeBDSM" to
                routes(
                    "/category/",
                    "",
                    "bdsm" to "BDSM",
                    "bondage" to "Bondage",
                    "lesbian-bdsm" to "Lesbian BDSM",
                    "homemade" to "Homemade",
                    "latex" to "Latex",
                    "spanked" to "Spanking",
                    "vintage" to "Vintage",
                    "real-amateur" to "Amateur",
                    "german-bdsm" to "German BDSM",
                    "lesbian-bondage" to "Lesbian Bondage",
                ),
            "Xnxx" to
                searches(
                    "Amateur",
                    "Homemade",
                    "BDSM",
                    "Bondage",
                    "Lesbian",
                    "Massage",
                    "POV",
                    "Vintage",
                    "Cosplay",
                    "Role Play",
                ),
            "XRares" to
                routes(
                    "/videos/",
                    "?type=public",
                    "amateur" to "Amateur",
                    "lesbian" to "Lesbian",
                    "bdsm" to "BDSM",
                    "fetish" to "Fetish",
                    "anal" to "Anal",
                    "milf" to "MILF",
                    "party" to "Party",
                    "stripping" to "Stripping",
                    "masturbation" to "Solo",
                    "handjob" to "Handjob",
                ),
        )
    }

    fun supports(id: String?) =
        id != null && id !in preserved && (id in existing || id in categories)

    fun needsListingPriority(id: String?) = id in congested

    fun query(path: String) =
        path.takeIf { it.startsWith(SEARCH_PREFIX) }?.removePrefix(SEARCH_PREFIX)

    fun sections(id: String, origin: String, declared: List<MainPageData>): List<MainPageData> {
        val added =
            categories[id].orEmpty().mapNotNull { section ->
                if (!ContentPolicy.accepts(section.name, source = id)) return@mapNotNull null
                val path =
                    if (id in absoluteRoutes) origin.trimEnd('/') + section.path else section.path
                MainPageData(section.name, path, true)
            }
        val preferredNames = preferred[id].orEmpty()
        val featured =
            declared
                .filter { it.name in preferredNames }
                .sortedBy { preferredNames.indexOf(it.name) }
        // Open a populated topic when the site's default feed is slower or less reliable.
        val opening =
            openingRow[id]?.let { name -> (added + declared).firstOrNull { it.name == name } }
        val first = if (opening == null) declared.take(1) else listOf(opening)
        return (first + featured + added + declared)
            .distinctBy { it.data.trimEnd('/') }
            .take(MAX_ROWS)
    }

    private fun routes(prefix: String, suffix: String, vararg entries: Pair<String, String>) =
        entries.map { (slug, name) -> Section(name, prefix + slug + suffix) }

    private fun searches(vararg topics: String) =
        topics.map { Section(it, SEARCH_PREFIX + it.lowercase()) }
}

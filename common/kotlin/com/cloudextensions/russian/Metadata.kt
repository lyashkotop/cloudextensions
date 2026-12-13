package com.cloudextensions.russian

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Collections
import java.util.Locale
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.ByteString.Companion.decodeBase64
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

private const val LISTING_LIMIT = 4096
private const val MIN_TOKEN_LENGTH = 40
private const val MAX_TOKEN_LENGTH = 4_096
private const val SCAN_LIMIT = 80
private const val TRAILER_BYTES = 7
private const val BYTE_MASK = 0xff
private const val STRING_MARKER = 0xd9
private const val MIN_ADDRESS_LENGTH = 12
private const val MIN_TITLE_WORDS = 3
private const val MIN_MATCH_WORDS = 4
private const val RECORD_LIMIT = 1024
private const val MAX_TAG_LENGTH = 100
private const val MIN_TAG_LENGTH = 3
private const val POSTER_TTL_NS = 180_000_000_000L
private const val MIN_TITLE_SPACES = 4
private const val MIN_MATCH_TAGS = 3
private const val MIN_KEY_WORDS = 3
private const val MIN_WIDTH = 96
private const val MIN_HEIGHT = 54
private const val THUMBNAIL_BONUS = 10
private const val TARGET_HEIGHT = 480
private const val HEX_BASE = 16
private const val MATCH_PREFIX = 5
private const val MAX_JSON_DEPTH = 12
private const val YEAR_DIGITS = 4
private const val MIN_YEAR = 1900
private const val MAX_YEAR = 2100
private const val SECONDS_PER_DAY = 86400
private const val MINUTE_GROUP = 3
private const val SECOND_GROUP = 4
private const val CLOCK_FIELDS = 3
private const val SECONDS_PER_HOUR = 3600
private const val MINUTES_PER_HOUR = 60
private const val SECONDS_PER_MINUTE = 60

/** Parses source fields only. Never derives tags from title words or a description from a URL. */
object Metadata {
    private data class CachedTitle(val text: String, val fromDetail: Boolean)

    private val titles = BoundedMap<String, MutableMap<String, CachedTitle>>(RECORD_LIMIT)
    private val russianTitle = Regex("[А-Яа-яЁё]")
    private val unavailableTitle =
        Regex(
            "(?iu)^(?:video (?:is )?(?:not found|unavailable|deleted)|unavailable video|" +
                "недоступное видео|видео недоступно|видео не найдено)[.!…]*$"
        )
    private val genericDetailTitle =
        Regex(
            "(?iu)^(?:video|watch video|watch online|loading|404|not found|видео|смотреть онлайн)[.!…]*$"
        )

    fun usableDetailTitle(value: String): Boolean =
        sourceValue(value) &&
            !unavailableTitle.matches(clean(value)) &&
            !genericDetailTitle.matches(clean(value))

    private data class CachedPoster(val url: String, val savedAtNanos: Long)

    private val posters =
        Collections.synchronizedMap(BoundedMap<String, CachedPoster>(RECORD_LIMIT))
    private val durations = Collections.synchronizedMap(BoundedMap<String, String>(RECORD_LIMIT))
    private val streakListingKeys =
        Collections.synchronizedMap(BoundedMap<String, String>(RECORD_LIMIT))
    private val tubeListingKeys =
        Collections.synchronizedMap(BoundedMap<String, String>(LISTING_LIMIT))
    private val tubeClipKeys =
        Collections.synchronizedMap(BoundedMap<String, String>(LISTING_LIMIT))
    private val hcListingKeys =
        Collections.synchronizedMap(BoundedMap<String, String>(LISTING_LIMIT))
    private val listingReuploads =
        Collections.synchronizedMap(BoundedMap<String, String>(LISTING_LIMIT))
    private val tubeErrorPrefix =
        Regex("""(?iu)^(?:видео недоступно|video (?:is )?unavailable)(?:[\s:!.–—-]+|$)""")
    private val hcPosterKeys = Collections.synchronizedMap(BoundedMap<String, String>(RECORD_LIMIT))
    private val hcLocalPoster = Regex("""^/vthumbs/(\d+)/[^/]+$""")
    private const val HC_PHRASE_WORDS = 4
    private val hcSourcePoster = Regex("""^/media/videos/tmb/(\d+)/[^/]+$""")
    private val hcClock = Regex("""(?:[0-9]+:)?[0-9]{1,2}:[0-9]{2}""")
    private val tubeClock = Regex("""(?:[0-9]+:)?[0-9]{1,2}:[0-9]{2}""")
    private val tubePublicId = Regex("[A-Za-z0-9]{6,32}")

    fun catalogueKey(source: String?, url: String): String =
        when (source) {
            "TubeBDSM" -> tubeListingKeys[url] ?: tubeDestinationKey(url)
            "HcBDSMX" -> hcListingKeys[videoKey(url)]
            else -> null
        } ?: videoKey(url)

    internal fun catalogueKeys(source: String?, url: String): Set<String> {
        val key = catalogueKey(source, url)
        val reupload = listingReuploadKey(source, url)
        return when (source) {
            "TubeBDSM" -> setOfNotNull(key, videoKey(url), reupload, tubeClipKeys[url])
            "HcBDSMX" -> {
                val keys = setOfNotNull(key, videoKey(url), reupload, hcPosterKeys[videoKey(url)])
                if (!key.startsWith("hcbdsm:clip:")) return keys
                val words = key.substringAfter("hcbdsm:clip:").substringAfterLast(':').split(' ')
                val prefix = key.substringBeforeLast(':')
                // Retitled copies sometimes insert one adjective inside the same phrase.
                val phrases =
                    words.windowed(HC_PHRASE_WORDS) +
                        words.windowed(HC_PHRASE_WORDS + 1).flatMap { window ->
                            (1 until window.lastIndex).map { skip ->
                                window.filterIndexed { index, _ -> index != skip }
                            }
                        }
                keys +
                    phrases
                        .filter { phrase ->
                            phrase.count { it.length > 2 } >= 2 &&
                                phrase.none { it.all(Char::isDigit) }
                        }
                        .map { "$prefix:phrase:${it.joinToString(" ")}" }
            }
            else -> setOfNotNull(key, reupload)
        }
    }

    private val tubeVideoPath = Regex("""^/videos?/(\d+)(?:/|$)""")

    fun tubeOutboundDestination(url: String): okhttp3.HttpUrl? {
        val buffer =
            url.toHttpUrlOrNull()
                ?.takeIf {
                    it.host.removePrefix("www.") == "tubebdsm.com" && it.encodedPath == "/out/"
                }
                ?.queryParameter("l")
                ?.takeIf { it.length in MIN_TOKEN_LENGTH..MAX_TOKEN_LENGTH }
                ?.decodeBase64() ?: return null
        // The redirect record includes a length-prefixed destination followed by feed-specific
        // fields.
        val scanEnd = minOf(SCAN_LIMIT, buffer.size - TRAILER_BYTES)
        return (1 until scanEnd).firstNotNullOfOrNull { index ->
            val size = buffer[index].toInt() and BYTE_MASK
            if (
                (buffer[index - 1].toInt() and BYTE_MASK) != STRING_MARKER ||
                    size !in MIN_ADDRESS_LENGTH..(buffer.size - index - 1)
            )
                return@firstNotNullOfOrNull null
            val value = buffer.substring(index + 1, index + 1 + size).utf8()
            if (value.any { it.isWhitespace() || it.isISOControl() })
                return@firstNotNullOfOrNull null
            value.toHttpUrlOrNull()
        }
    }

    private fun tubeDestinationKey(url: String): String? {
        val address = url.toHttpUrlOrNull() ?: return null
        val destination =
            if (address.host.removePrefix("www.") == "tubebdsm.com") {
                tubeOutboundDestination(url) ?: return null
            } else address
        val host = destination.host.removePrefix("www.")
        if (host == "tubebdsm.com") return null
        val video = tubeVideoPath.find(destination.encodedPath)?.groupValues?.get(1)
        return "tubebdsm:original:" +
            (video?.let { "$host/video/$it" } ?: videoKey(destination.toString()))
    }

    private fun tubeDuration(card: Element): String =
        card
            .selectFirst(".item-meta-container .badge:not(.rating-badge)")
            ?.text()
            ?.substringAfterLast('/')
            ?.let { tubeClock.find(it)?.value }
            ?.let(::timing)
            .orEmpty()

    private fun rememberTubeKey(card: Element, url: String, title: String, duration: String) {
        val partner = card.selectFirst("a.item-source")?.text()?.lowercase(Locale.ROOT).orEmpty()
        val label = title.lowercase(Locale.ROOT)
        val key =
            tubeDestinationKey(url)
                ?: when {
                    duration.isNotBlank() &&
                        !isTruncatedTitle(title) &&
                        titleWord.findAll(label).take(MIN_TITLE_WORDS).count() == MIN_TITLE_WORDS ->
                        "tubebdsm:clip:$duration:$label"
                    duration.isNotBlank() && partner.isNotBlank() && !isTruncatedTitle(title) ->
                        "tubebdsm:partner:$partner:$duration:$label"
                    else ->
                        card.attr("data-public-id").takeIf(tubePublicId::matches)?.let {
                            "tubebdsm:id:$it"
                        }
                }
        if (key != null) tubeListingKeys[url] = key
        val originalTitle = localizedTitle(card, "en").orEmpty().ifBlank { title }
        val words =
            titleWord.findAll(originalTitle.lowercase(Locale.ROOT)).map { it.value }.toList()
        if (
            duration.isNotBlank() &&
                words.size >= MIN_MATCH_WORDS &&
                !isTruncatedTitle(originalTitle)
        ) {
            tubeClipKeys[url] = "tubebdsm:mirror:$duration:${words.joinToString(" ")}"
        }
    }

    private val streakStudioPrefix = Regex("""(?i)^sex\s+and\s+submission\s*[-–—:]\s*""")
    private val titleWord = Regex("""[\p{L}\p{N}]+""")
    private val listedTags =
        Collections.synchronizedMap(BoundedMap<String, List<String>>(RECORD_LIMIT))
    private val stopTag =
        Regex(
            "(?iu)^(?:ра|для|и|а|но|что|это|как|при|the|and|for|with|from|of|to|in|on|an?|home|" +
                "главная|tags|теги|categories|категории|all videos|все видео|(?:free |hd )?porn(?: " +
                "videos?)?|порно(?: видео)?|xxx|hd|sd|[48]k|[0-9]{3,4}p)$"
        )
    private val shortTag = Regex("[A-Za-z0-9\\u3040-\\u30ff\\u3400-\\u9fff]{2}")
    private val promo =
        Regex(
            "(?iu)(?:смотрите (?:у нас|онлайн|бесплатно)|смотреть (?:онлайн|бесплатно)|бесплатные " +
                "порно видео|watch (?:online|for free)|free porn videos|best porn site)"
        )
    private val whitespace = Regex("\\s+")
    private val minuteSecondClock = Regex("""(?i)([0-9]+)\s*m\s*:?\s*([0-5]?[0-9])\s*s""")
    private val truncated = Regex("(?:…|\\.\\.\\.)$")
    private val placeholderPath =
        Regex(
            "(?i)/(?:flags?|logos?|avatars?|icons?)/|/(?:logo|favicon|spacer|blank|transparent|" +
                "placeholder|loading)(?:[_.][^/]*)?$"
        )
    private val badgeClass = Regex("(?i)(?:flag|logo|avatar|icon|badge)")
    private val thumbnailClass = Regex("(?i)(thumb|poster|video-img|card__image|widescreen)")
    private val emptyMessage =
        Regex(
            "(?iu)(?:ничего не найдено|ничего не нашлось|нет результатов|no (?:results|videos|" +
                "matches|posts)(?: found)?|nothing found|0 результатов)"
        )
    private const val tagSelector =
        ".tags .tags-list a, .tags-list.single-vide a, .video-info #tab1 .tags-outer a, " +
            "#video-info-tags li.vit-tag a, #video-info-tags li.vit-category a, .tag-list li a, " +
            ".video-tags-list a.is-keyword, .video-taxonomy .tax-tags a, .video-taxonomy " +
            ".tax-feature-tags a, .video-tags a, .video_tags a, #video-tags a, #tags a, .tagsbox a," +
            " #tab_video_info .item a[href*=/tag], #tab_video_info .item a[href*=/categor], " +
            ".item_info a[href*=/tag/], .item_info a[href*=/category/], .video-info a[rel=tag], " +
            ".video-info .tags a, .video-info .categories a, .video-details .tags a, " +
            ".video-details .categories a, .video-links a[rel=tag], .video-taxonomy " +
            ".tax-categories a, [itemprop=genre]"

    fun sourceValue(raw: String?): Boolean =
        !raw.isNullOrBlank() && raw.trim().lowercase(Locale.ROOT) !in setOf("null", "undefined")

    fun description(raw: String?, title: String): String {
        val value = clean(raw)
        if (
            !sourceValue(value) ||
                value.trimEnd('.', '!', '?').equals(title.trimEnd('.', '!', '?'), true)
        )
            return ""
        val boilerplate =
            Regex(
                "(?iu)(?:watch .+ on [\\p{L}\\d.-]+|смотр(?:и|еть|ите) .+ (?:на|в) .+|free porn video|" +
                    "бесплатн[а-яё]* порно|subscribe|sign up|register (?:now|for)|download (?:now|for " +
                    "free)|visit (?:our|the) site|лучший порно|подписывай|зарегистрируй)"
            )
        if (boilerplate.containsMatchIn(value) || value.equals("Video $title HQ Mp4", true))
            return ""
        if (!promo.containsMatchIn(value)) return value
        return value
            .split(Regex("(?<=[.!?])\\s+|[\\r\\n]+"))
            .filter {
                it.isNotBlank() &&
                    !promo.containsMatchIn(it) &&
                    !it.trimEnd('.', '!', '?').equals(title.trimEnd('.', '!', '?'), true)
            }
            .joinToString(" ")
    }

    fun tag(raw: String): String? =
        clean(raw).takeIf {
            sourceValue(it) &&
                it.length <= MAX_TAG_LENGTH &&
                (it.length >= MIN_TAG_LENGTH || shortTag.matches(it)) &&
                !stopTag.matches(it)
        }

    fun alias(from: String, to: String) {
        val a = videoKey(from)
        val b = videoKey(to)
        if (a != b)
            synchronized(titles) {
                titles[a]?.let { aliases ->
                    val target = titles.getOrPut(b) { mutableMapOf() }
                    for ((language, title) in aliases) target.putIfAbsent(language, title)
                }
            }
        synchronized(posters) { posters[a]?.let { posters[b] = it } }
        durations[a]?.let { durations[b] = it }
    }

    fun imageUrl(base: String, raw: String?): String? =
        raw?.trim()
            ?.takeUnless {
                it.isBlank() || it.lowercase(Locale.ROOT) in setOf("null", "undefined", "false")
            }
            ?.let { absolute(base, it.replace("\\/", "/").replace("&amp;", "&")) }
            ?.takeUnless {
                val path = java.net.URI(it).path.orEmpty().lowercase(Locale.ROOT)
                path.endsWith(".svg") ||
                    path.endsWith("/null") ||
                    path.endsWith("/undefined") ||
                    placeholderPath.containsMatchIn(path)
            }

    fun rememberPoster(url: String, raw: String?): String? {
        val key = videoKey(url)
        val valid = imageUrl(url, raw) ?: return posters[key]?.url
        posters[key] = CachedPoster(valid, System.nanoTime())
        return valid
    }

    fun savedPoster(url: String): String? =
        posters[videoKey(url)]?.takeIf { System.nanoTime() - it.savedAtNanos < POSTER_TTL_NS }?.url

    fun choosePoster(url: String, vararg candidates: String?): String? =
        savedPoster(url)
            ?: candidates
                .firstNotNullOfOrNull { imageUrl(url, it) }
                ?.also { rememberPoster(url, it) }
            ?: posters[videoKey(url)]?.url

    fun clean(value: String?) =
        value.orEmpty().replace('\u00a0', ' ').replace(whitespace, " ").trim()

    private fun value(e: Element?): String =
        e?.let {
                listOf(it.attr("content"), it.attr("datetime"), it.text())
                    .firstOrNull(String::isNotBlank)
            }
            .orEmpty()

    internal fun isTruncatedTitle(title: String): Boolean = truncated.containsMatchIn(title.trim())

    internal fun cardTags(url: String): List<String> = listedTags[videoKey(url)].orEmpty()

    internal fun streakReuploadKey(url: String): String? = streakListingKeys[videoKey(url)]

    private fun listingVideoKey(source: String?, url: String): String =
        "$source:" +
            if (source == "NoodleMagazine") NoodleCatalogue.identity(url) else videoKey(url)

    internal fun listingReuploadKey(source: String?, url: String): String? =
        listingReuploads[listingVideoKey(source, url)]

    private fun rememberListingReupload(
        source: String,
        url: String,
        title: String,
        duration: String,
        tags: Collection<String>,
    ) {
        if (duration.isBlank()) return
        val titleKey = titleIdentity(title) ?: return
        val fingerprint =
            if (titleKey.count { it == ' ' } >= MIN_TITLE_SPACES) titleKey
            else {
                val tagKeys =
                    tags.mapNotNull(::tag).map { it.lowercase(Locale.ROOT) }.distinct().sorted()
                if (tagKeys.size < MIN_MATCH_TAGS) return
                "$titleKey:${tagKeys.joinToString("|")}"
            }
        listingReuploads.putIfAbsent(
            listingVideoKey(source, url),
            "$source:reupload:$duration:$fingerprint",
        )
    }

    internal fun hcHasDuration(url: String): Boolean =
        durations[videoKey(url)]?.isNotBlank() == true

    internal fun titleIdentity(title: String): String? {
        if (isTruncatedTitle(title)) return null
        val words = titleWord.findAll(title.lowercase(Locale.ROOT)).map { it.value }.toList()
        return words.joinToString(" ").takeIf { words.size >= MIN_KEY_WORDS }
    }

    fun title(
        url: String,
        candidates: List<String>,
        language: String = "",
        fromDetail: Boolean = false,
    ): String {
        val values =
            candidates.map(::clean).filter {
                sourceValue(it) &&
                    !unavailableTitle.matches(it) &&
                    (!fromDetail || !genericDetailTitle.matches(it))
            }
        val preferred =
            if (language == "ru") values.filter(russianTitle::containsMatchIn).ifEmpty { values }
            else values
        fun isExtension(full: String, prefix: String) =
            full.length > prefix.length &&
                full.startsWith(prefix.replace(truncated, "").trim(), ignoreCase = true)
        var candidate =
            preferred.firstOrNull { !isTruncatedTitle(it) } ?: preferred.firstOrNull().orEmpty()
        for (value in preferred) if (isExtension(value, candidate)) candidate = value

        return synchronized(titles) {
            val key = videoKey(url)
            val cached = titles[key]?.get(language)
            if (candidate.isBlank()) return@synchronized cached?.text.orEmpty()
            val localized = language == "ru" && russianTitle.containsMatchIn(candidate)
            val cachedLocalized =
                language == "ru" && russianTitle.containsMatchIn(cached?.text.orEmpty())
            val selected =
                when {
                    cached == null || localized && !cachedLocalized ->
                        CachedTitle(candidate, fromDetail)
                    cachedLocalized && !localized -> cached
                    fromDetail && !isTruncatedTitle(candidate) -> CachedTitle(candidate, true)
                    cached.fromDetail && !isTruncatedTitle(cached.text) -> cached
                    isExtension(candidate, cached.text) && !isTruncatedTitle(candidate) ->
                        CachedTitle(candidate, cached.fromDetail || fromDetail)
                    isTruncatedTitle(cached.text) -> CachedTitle(candidate, fromDetail)
                    else -> cached
                }
            titles.getOrPut(key) { mutableMapOf() }[language] = selected
            selected.text
        }
    }

    fun poster(element: Element, base: String): String? {
        val images =
            if (element.tagName() in listOf("img", "video")) listOf(element)
            else element.select("img,video[poster]").toList()
        // A flag/badge may precede the thumbnail inside the same video card.
        val ranked =
            images
                .filter { image ->
                    val badge = badgeClass.containsMatchIn(image.className() + " " + image.id())
                    val width = image.attr("width").toIntOrNull()
                    val height = image.attr("height").toIntOrNull()
                    !badge &&
                        !(width != null &&
                            height != null &&
                            width < MIN_WIDTH &&
                            height < MIN_HEIGHT)
                }
                .sortedByDescending { image ->
                    val names = image.className()
                    (if (thumbnailClass.containsMatchIn(names)) THUMBNAIL_BONUS else 0) +
                        (if (image.tagName() == "img") 1 else 0)
                }
        for (image in ranked) {
            fun candidate(value: String?) = imageUrl(base, value)
            for (name in
                listOf(
                    "data-src",
                    "data-original",
                    "data-s",
                    "data-lazy-src",
                    "data-image",
                    "data-cfsrc",
                    "data-thumb",
                    "data-thumbnail",
                    "data-poster",
                    "poster",
                )) candidate(image.attr(name))?.let {
                return it
            }
            val source =
                image
                    .parent()
                    ?.takeIf { it.tagName() == "picture" }
                    ?.selectFirst("source[data-srcset],source[srcset]")
            val set =
                image
                    .attr("data-srcset")
                    .ifBlank { image.attr("srcset") }
                    .ifBlank {
                        source?.attr("data-srcset").orEmpty().ifBlank {
                            source?.attr("srcset").orEmpty()
                        }
                    }
            if (!set.startsWith("data:")) {
                val entries =
                    set.split(',').mapNotNull { entry ->
                        val parts = entry.trim().split(whitespace)
                        val url = candidate(parts.firstOrNull()) ?: return@mapNotNull null
                        url to (parts.getOrNull(1)?.removeSuffix("w")?.toIntOrNull() ?: 0)
                    }
                (entries.filter { it.second >= TARGET_HEIGHT }.minByOrNull { it.second }
                        ?: entries.maxByOrNull { it.second })
                    ?.first
                    ?.let {
                        return it
                    }
            }
            candidate(image.attr("src"))?.let {
                return it
            }
        }
        return null
    }

    private fun localizedTitle(element: Element?, language: String): String? {
        if (element == null || language.isBlank()) return null
        val node =
            if (element.hasAttr("data-video-title-translations")) element
            else element.selectFirst("[data-video-title-translations]") ?: return null
        val raw =
            try {
                JSONObject(node.attr("data-video-title-translations")).optString(language)
            } catch (_: Exception) {
                return null
            }
        if (!sourceValue(raw)) return null
        // Some site dictionaries escape Unicode twice inside the HTML JSON attribute.
        return Regex("""\\u([0-9a-fA-F]{4})""").replace(raw) {
            it.groupValues[1].toInt(HEX_BASE).toChar().toString()
        }
    }

    fun cards(page: Element, spec: SiteSpec, applyContentFilter: Boolean = true): List<VideoCard> {
        val result = LinkedHashMap<String, VideoCard>()
        val listingIdentities = hashSetOf<String>()
        for (card in page.select(spec.cards)) {
            if (
                spec.id == "ThisVid" &&
                    card.selectFirst(
                        ".private,.icon-private,.svg-icon-private,img[src*=bg_private_video]"
                    ) != null
            )
                continue
            val link =
                if (card.tagName() == "a" && card.hasAttr("href")) card
                else card.selectFirst(spec.link) ?: continue
            val url = absolute(page.baseUri(), link.attr("href")) ?: continue
            val image = card.selectFirst("img")
            val heading = card.selectFirst(spec.titleSelector)
            val tube = spec.id == "TubeBDSM"
            val visible =
                if (tube && heading != null) {
                    val title = heading.clone()
                    val notice = heading.attr("data-error-title")
                    if (notice.isNotBlank())
                        title.children().filter { it.text() == notice }.forEach { it.remove() }
                    title.text()
                } else heading?.text().orEmpty()
            val candidates =
                listOf(
                    localizedTitle(card, spec.titleLanguage).orEmpty(),
                    card.attr("data-full-title"),
                    link.attr("data-full-title"),
                    heading?.attr("data-full-title").orEmpty(),
                    link.attr("title"),
                    link.attr("aria-label"),
                    image?.attr("alt").orEmpty(),
                    heading?.attr("title").orEmpty(),
                    visible,
                    image?.attr("aria-label").orEmpty(),
                    card.attr("data-title"),
                    link.attr("data-title"),
                    heading?.attr("data-title").orEmpty(),
                )
            val label =
                title(
                    url,
                    if (tube) candidates.map { clean(it).replaceFirst(tubeErrorPrefix, "") }
                    else candidates,
                    language = spec.titleLanguage,
                )
            if (label.isBlank()) continue
            val tags =
                (card.select("[rel=tag], [data-tag]").flatMap {
                        listOf(it.text(), it.attr("data-tag"))
                    } + listOf(card.attr("data-orientation"), link.attr("data-orientation")))
                    .map(::clean)
                    .filter(String::isNotBlank)
                    .distinct()
            if (tags.isNotEmpty()) listedTags[videoKey(url)] = tags
            if (applyContentFilter && !ContentPolicy.accepts(label, tags, source = spec.id))
                continue
            val clocks =
                card
                    .select(".prop span,.video_length,.m_time")
                    .map { clean(it.text()) }
                    .filter { it.matches(Regex("(?:[0-9]+:)?[0-9]{1,2}:[0-9]{2}")) }
            val duration =
                (card
                        .select(
                            ".duration, .card__duration, .video-duration, .time, [data-duration]"
                        )
                        .asSequence()
                        .map { timing(it.attr("data-duration").ifBlank { it.text() }) }
                        .toList() + clocks.map(::timing))
                    .firstOrNull(String::isNotBlank)
                    .orEmpty()
            val fullDuration =
                when {
                    tube -> tubeDuration(card).ifBlank { duration }
                    spec.id == "HcBDSMX" ->
                        duration.ifBlank {
                            card
                                .select("span")
                                .firstNotNullOfOrNull { span ->
                                    span
                                        .ownText()
                                        .takeIf { it.matches(hcClock) }
                                        ?.let(::timing)
                                        ?.takeIf(String::isNotBlank)
                                }
                                .orEmpty()
                        }
                    else -> duration
                }
            if (fullDuration.isNotBlank()) durations[videoKey(url)] = fullDuration
            if (tube) rememberTubeKey(card, url, label, fullDuration)
            if (spec.id == "BDSMStreak") {
                val exactDuration = timing(card.selectFirst(".duration-pill")?.text())
                val words =
                    titleWord
                        .findAll(streakStudioPrefix.replaceFirst(label, "").lowercase(Locale.ROOT))
                        .take(MATCH_PREFIX)
                        .map { it.value }
                        .toList()
                if (exactDuration.isNotBlank() && words.size == MATCH_PREFIX) {
                    streakListingKeys[videoKey(url)] =
                        "bdsmstreak:reupload:$exactDuration:${words.joinToString(" ")}"
                }
            }
            val picture = poster(link, page.baseUri()) ?: poster(card, page.baseUri())
            if (picture != null) rememberPoster(url, picture)
            if (spec.id == "HcBDSMX") rememberHcKeys(url, label, fullDuration, picture)
            rememberListingReupload(spec.id, url, label, fullDuration, tags)
            val key = catalogueKey(spec.id, url)
            val identities =
                if (spec.id == "NoodleMagazine") NoodleCatalogue.keys(url)
                else catalogueKeys(spec.id, url)
            val duplicate = identities.any(listingIdentities::contains)
            listingIdentities.addAll(identities)
            if (duplicate) continue
            if (key !in result) {
                result[key] = VideoCard(label, url, picture, fullDuration, tags)
            }
        }
        return result.values.toList()
    }

    private fun rememberHcKeys(url: String, title: String, duration: String, poster: String?) {
        val id = videoKey(url)
        if (duration.isNotBlank())
            titleIdentity(title)?.let { hcListingKeys.putIfAbsent(id, "hcbdsm:clip:$duration:$it") }
        val image = poster?.toHttpUrlOrNull() ?: return
        val host = image.host
        if (host == "hcbdsm.com" || host.endsWith(".hcbdsm.com")) {
            hcLocalPoster.matchEntire(image.encodedPath)?.let {
                hcPosterKeys.putIfAbsent(id, "hcbdsm:thumbnail:${it.groupValues[1]}")
            }
            return
        }
        if (host != "bdsmstreak.com" && !host.endsWith(".bdsmstreak.com")) return
        val sourceId = hcSourcePoster.matchEntire(image.encodedPath)?.groupValues?.get(1) ?: return
        hcPosterKeys.putIfAbsent(id, "hcbdsm:source:$sourceId")
    }

    fun emptySearch(page: Document, request: PageRequest): Boolean {
        val current = java.net.URI(page.baseUri())
        // ThisVid renders trending blocks when no search matches. Those are never search results.
        val requested = java.net.URI(request.url)
        if (
            requested.host.orEmpty().removePrefix("www.") == "thisvid.com" &&
                requested.path.orEmpty().startsWith("/search/") &&
                page.selectFirst("#list_videos_common_videos_list_items") == null
        )
            return true
        if (
            requested.host.orEmpty().removePrefix("www.") == "tubebdsm.com" &&
                (requested.path.orEmpty().startsWith("/search") ||
                    current.path.orEmpty().startsWith("/search/")) &&
                page.select("#content h3, .search-block h3").any {
                    it.closest(".card") == null && emptyMessage.containsMatchIn(it.text())
                }
        )
            return true
        val redirected =
            request.data == null &&
                java.net.URI(request.url).path.orEmpty().contains("search") &&
                current.path.orEmpty().trim('/').isEmpty() &&
                current.query.isNullOrBlank()
        return page.attr("data-response-code") == "404" ||
            redirected ||
            page.body().hasClass("search-no-results") ||
            page
                .select(
                    "h1,h2,.empty,.no-results,.no-result,.nothing-found,.list-videos .message,.message"
                )
                .any { emptyMessage.containsMatchIn(it.text()) }
    }

    fun searchCards(page: Document, spec: SiteSpec, request: PageRequest): List<VideoCard> =
        searchCards(page, spec, emptySearch(page, request))

    internal fun searchCards(page: Element, spec: SiteSpec, empty: Boolean): List<VideoCard> {
        if (empty) return emptyList()
        val searchSpec =
            if (spec.id == "ThisVid")
                spec.copy(cards = "#list_videos_common_videos_list_items a.tumbpu:has(img)")
            else spec
        return cards(page, searchSpec)
    }

    fun ownVideo(page: Document): JSONObject? {
        val candidates = mutableListOf<JSONObject>()
        fun scan(node: Any?, depth: Int) {
            if (depth > MAX_JSON_DEPTH) return
            when (node) {
                is JSONObject -> {
                    val kind = node.opt("@type")
                    val types =
                        if (kind is JSONArray) (0 until kind.length()).map { kind.optString(it) }
                        else listOf(kind?.toString().orEmpty())
                    if (types.any { it.substringAfterLast('/').equals("VideoObject", true) })
                        candidates += node
                    for (key in
                        listOf("@graph", "mainEntity", "video", "itemListElement", "item")) if (
                        node.has(key)
                    )
                        scan(node.opt(key), depth + 1)
                }
                is JSONArray -> for (i in 0 until node.length()) scan(node.opt(i), depth + 1)
            }
        }
        for (script in page.select("script[type=application/ld+json]")) try {
            scan(JSONTokener(script.data()).nextValue(), 0)
        } catch (_: Exception) {}
        val identities =
            (listOf(page.baseUri()) +
                    page.select("link[rel=canonical],meta[property=og:url]").map {
                        it.attr("href").ifBlank { it.attr("content") }
                    })
                .mapNotNull { absolute(page.baseUri(), it)?.let(::videoKey) }
                .toSet()
        fun identity(raw: Any?): String =
            when (raw) {
                is JSONObject -> raw.optString("@id").ifBlank { raw.optString("url") }
                is String -> raw
                else -> ""
            }
        return candidates.firstOrNull { v ->
            listOf(v.opt("url"), v.opt("@id"), v.opt("mainEntityOfPage"))
                .map(::identity)
                .filter(String::isNotBlank)
                .any { absolute(page.baseUri(), it)?.let(::videoKey) in identities }
        }
            ?: candidates.singleOrNull()?.takeIf {
                it.optString("url").isBlank() && it.optString("@id").substringBefore('#').isBlank()
            }
    }

    fun detail(page: Document, spec: SiteSpec): VideoDetail {
        val data = ownVideo(page)
        val heading =
            (if (spec.detailTitleSelector.isNotBlank()) page.selectFirst(spec.detailTitleSelector)
                else null)
                ?.text()
                ?: page
                    .selectFirst(
                        "h1[itemprop=name], h1.video-page-title, h1.single-entry-title, main h1, h1:not(.site-title)"
                    )
                    ?.text()
                    .orEmpty()
        val titleFields =
            listOf(
                    localizedTitle(page.selectFirst("h1"), spec.titleLanguage).orEmpty(),
                    heading,
                    data?.optString("name").orEmpty(),
                )
                .filter(String::isNotBlank)
        val rawTitle =
            title(
                page.baseUri(),
                titleFields.ifEmpty {
                    listOf(page.selectFirst("meta[property=og:title]")?.attr("content").orEmpty())
                },
                language = spec.titleLanguage,
                fromDetail = titleFields.any(::sourceValue),
            )
        val tags = mutableListOf<String>()
        fun add(raw: String?) {
            val label = raw?.let(::tag) ?: return
            if (tags.none { it.equals(label, true) }) tags += label
        }
        for (e in page.select(spec.tagSelector.ifBlank { tagSelector })) {
            if (
                e.closest(
                    "nav,header,aside,.related,.related-videos,#related-videos,#relateddiv,.tax-extra"
                ) == null &&
                    (e.closest("footer") == null ||
                        e.closest("article .single-entry-footer,article .entry-footer") != null)
            )
                add(if (e.tagName() == "meta") e.attr("content") else e.text())
        }
        if (tags.isEmpty() && data != null)
            for (key in listOf("genre")) {
                when (val item = data.opt(key)) {
                    is JSONArray -> for (i in 0 until item.length()) add(item.optString(i))
                    is String -> item.split(',', ';').forEach(::add)
                }
            }
        if (tags.isEmpty())
            page.select("meta[property=video:tag],meta[property=og:video:tag]").forEach {
                add(it.attr("content"))
            }
        val semanticDescription =
            page.select("[itemprop=description]").filter {
                it.closest(".related,.related-videos,#related-videos,#relateddiv") == null
            }
        val descriptionFields =
            listOf(
                    ".video-description, .video_description, #video-description, #video_description, " +
                        "#tab_video_info .description, .item_info .description, .description-container",
                    spec.descriptionSelector,
                )
                .filter(String::isNotBlank)
                .joinToString(",")
        val summaryCandidates =
            page
                .select(descriptionFields)
                .filter {
                    it.closest(".related,.related-videos,#related-videos,#relateddiv") == null
                }
                .map(::value) +
                listOf(data?.optString("description").orEmpty()) +
                semanticDescription.map(::value)
        val summary =
            summaryCandidates
                .map { description(it, rawTitle) }
                .firstOrNull(String::isNotBlank)
                .orEmpty()
        val durationCandidates =
            listOf(data?.optString("duration").orEmpty()) +
                page
                    .select(
                        listOf(
                                "[itemprop=duration],meta[property=video:duration],meta[property=og:video:duration]," +
                                    "meta[property=og:duration],.video-info .duration," +
                                    ".item_info .duration,.video-details " +
                                    ".duration,.video-duration",
                                spec.durationSelector,
                            )
                            .filter(String::isNotBlank)
                            .joinToString(",")
                    )
                    .filter {
                        it.closest(
                            ".related,.related-videos,#related-videos,#relateddiv,nav,aside"
                        ) == null
                    }
                    .map(::value)
        val duration =
            durationCandidates.asSequence().map(::timing).firstOrNull(String::isNotBlank)
                ?: durations[videoKey(page.baseUri())].orEmpty()
        if (duration.isNotBlank()) durations[videoKey(page.baseUri())] = duration
        val thumbnail = data?.opt("thumbnailUrl")
        fun picture(value: Any?): String? =
            when (value) {
                is JSONObject ->
                    value.optString("url").ifBlank {
                        value.optString("contentUrl").ifBlank { value.optString("@id") }
                    }
                is String -> value
                else -> null
            }
        val structuredPoster =
            if (thumbnail is JSONArray)
                (0 until thumbnail.length()).firstNotNullOfOrNull { picture(thumbnail.opt(it)) }
            else picture(thumbnail)
        val poster =
            choosePoster(
                page.baseUri(),
                structuredPoster,
                page.selectFirst("meta[property=og:image]")?.attr("content"),
                page.selectFirst("meta[name=og:image]")?.attr("content"),
                page.selectFirst("video[poster]")?.attr("poster"),
                page.selectFirst("link[rel=image_src]")?.attr("href"),
            )
        if (spec.id == "HcBDSMX") rememberHcKeys(page.baseUri(), rawTitle, duration, poster)
        rememberListingReupload(spec.id, page.baseUri(), rawTitle, duration, tags)
        val year =
            data?.optString("uploadDate")?.take(YEAR_DIGITS)?.toIntOrNull()?.takeIf {
                it in MIN_YEAR..MAX_YEAR
            }
        return VideoDetail(rawTitle, poster, summary, tags, duration, year)
    }

    /**
     * Duration belongs to the host metadata field; the plot contains only the source description.
     */
    fun plot(detail: VideoDetail) = detail.description

    fun timing(raw: String?): String {
        val clock = clean(raw)
        val units = minuteSecondClock.matchEntire(clock)
        val text =
            when {
                units != null -> "PT${units.groupValues[1]}M${units.groupValues[2]}S"
                clock.startsWith("T", true) -> "P$clock"
                else -> clock
            }
        if (text.isBlank()) return ""
        return try {
            val seconds =
                when {
                    text.matches(Regex("[0-9]+(?:\\.[0-9]+)?")) -> text.toBigDecimal()
                    text.matches(Regex("(?i)[0-9]+\\s*(?:s|sec|secs|seconds?)")) ->
                        text.takeWhile(Char::isDigit).toBigDecimal()
                    text.matches(Regex("(?i)[0-9]+\\s*(?:m|min|mins|minutes?)")) ->
                        text.takeWhile(Char::isDigit).toBigDecimal() *
                            BigDecimal(SECONDS_PER_MINUTE)
                    text.startsWith("P", true) -> {
                        val m =
                            Regex(
                                    "(?i)^P(?:(\\d+)D)?T(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+(?:\\.\\d+)?)S)?$"
                                )
                                .matchEntire(text) ?: return ""
                        fun n(i: Int) = m.groupValues[i].ifBlank { "0" }.toBigDecimal()
                        n(1) * BigDecimal(SECONDS_PER_DAY) +
                            n(2) * BigDecimal(SECONDS_PER_HOUR) +
                            n(MINUTE_GROUP) * BigDecimal(SECONDS_PER_MINUTE) +
                            n(SECOND_GROUP)
                    }
                    text.matches(Regex("(?:[0-9]+:)?[0-9]{1,2}:[0-9]{2}(?:\\.[0-9]+)?")) -> {
                        val p = text.split(':')
                        val tail = p.last().toBigDecimal()
                        val minutes = p[p.size - 2].toLong()
                        if (
                            tail >= BigDecimal(SECONDS_PER_MINUTE) ||
                                (p.size == CLOCK_FIELDS && minutes >= MINUTES_PER_HOUR)
                        )
                            return ""
                        tail +
                            BigDecimal(minutes * SECONDS_PER_MINUTE) +
                            if (p.size == CLOCK_FIELDS) BigDecimal(p[0].toLong() * SECONDS_PER_HOUR)
                            else BigDecimal.ZERO
                    }
                    else -> return ""
                }
            if (seconds <= BigDecimal.ZERO) return ""
            val whole = seconds.setScale(0, RoundingMode.DOWN).longValueExact()
            val rest = seconds.remainder(BigDecimal(SECONDS_PER_MINUTE)).stripTrailingZeros()
            val tail = (if (rest < BigDecimal.TEN) "0" else "") + rest.toPlainString()
            if (whole >= SECONDS_PER_HOUR)
                String.format(
                    Locale.ROOT,
                    "%d:%02d:",
                    whole / SECONDS_PER_HOUR,
                    whole / SECONDS_PER_MINUTE % MINUTES_PER_HOUR,
                ) + tail
            else String.format(Locale.ROOT, "%02d:", whole / SECONDS_PER_MINUTE) + tail
        } catch (_: ArithmeticException) {
            ""
        } catch (_: NumberFormatException) {
            ""
        }
    }
}

package com.cloudextensions.russian

import android.content.Context
import android.content.SharedPreferences
import com.lagradost.cloudstream3.app
import java.net.URLEncoder
import java.util.Collections
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

private const val TRANSLATION_CACHE_SIZE = 256
private const val SERVICE_CACHE_SIZE = 16
private const val MAX_COOLDOWN_SECONDS = 300L
private const val DEFAULT_COOLDOWN_SECONDS = 60L
private const val MILLIS_PER_SECOND = 1000L
private const val MAX_QUERY_WORDS = 3
private const val RETRY_DELAY_MS = 40L
private const val CONTEXT_TIMEOUT_MS = 3200L
private const val SERVICE_TIMEOUT_MS = 1800L

object Translation {
    @Volatile private var shared: SharedPreferences? = null

    fun configure(context: Context) {
        shared =
            context.applicationContext.getSharedPreferences(
                "cloudextensions-translations",
                Context.MODE_PRIVATE,
            )
    }

    private val dictionary =
        mapOf(
            "naked" to "голая",
            "girlfriend" to "подруга",
            "girlfriends" to "подруги",
            "bdsm" to "бдсм",
            "training" to "обучение",
            "guy" to "парень",
            "nurse" to "медсестра",
            "woman" to "женщина",
            "girl" to "девушка",
            "man" to "мужчина",
            "mother" to "мать",
            "mom" to "мама",
            "aunt" to "тётя",
            "lesbian" to "лесбиянка",
            "lesbians" to "лесбиянки",
            "spanking" to "порка",
            "two words" to "два слова",
            "russian slaves" to "русские рабыни",
            "russian slave" to "русская рабыня",
            "slave" to "рабыня",
        )
    private val searchGroups =
        listOf(
            setOf("домашка", "домашнее", "любительское", "homemade", "amateur", "amateurs"),
            setOf("бдсм", "bdsm"),
            setOf("анал", "анальный секс", "anal", "anal sex"),
            setOf("порка", "spanking", "whipping", "whipped"),
            setOf("связывание", "бондаж", "bondage"),
            setOf("фетиш", "fetish"),
            setOf("лесби", "лесбиянки", "lesbian", "lesbians"),
            setOf("милф", "milf", "milfs"),
            setOf("групповое", "групповой секс", "group sex"),
        )
    private val genreQualifiers =
        Regex("""(?iu)^(?:порно|видео|porn|videos?) +| +(?:порно|видео|porn|videos?)$""")

    fun searchAliases(query: String): Set<String> {
        val label = Metadata.clean(query.replace('-', ' ').replace('_', ' ')).lowercase(Locale.ROOT)
        val term = genreQualifiers.replace(genreQualifiers.replace(label, ""), "")
        val canonical =
            when (term) {
                "home made",
                "real homemade",
                "русское домашнее",
                "russian homemade" -> "homemade"
                "анальное",
                "анальный",
                "анал секс" -> "анал"
                else -> term
            }
        return searchGroups.firstOrNull { canonical in it }.orEmpty()
    }

    // Keep additional title forms local to the catalogues that index them separately.
    fun catalogueAliases(aliases: Set<String>, providerId: String?): Set<String> {
        if ("порка" !in aliases) return aliases
        return when (providerId) {
            "Domashka", "Poebon" -> aliases + listOf("отшлепал", "шлепает", "выпорол")
            "PornoMoloko" -> aliases + listOf("отшлепал", "выпорол")
            else -> aliases
        }
    }

    private val spankingWord =
        Regex("""порк[аиуе]|поркой|(?:вы)?пор(?:оть|ол[аио]?|ют|ет)|(?:от|на)?шлеп(?:ал[аио]?|а[ею]т|ать|ки|ков)|спанкинг|spank(?:s|ed|ing)?|whip(?:s|ped|ping)?""")

    fun matchesSpankingWord(word: String) = spankingWord.matches(word)

    private val titleWord = Regex("""[\p{L}\p{N}]+""")
    private val beltStrike = Regex("""(?<![\p{L}\p{N}])(?:бьет|бьют|бил[аи]?|ударил[аи]?)\s+(?:[а-я]+\s+){0,3}(?:ремнем|плетью|розгами|кнутом)(?![\p{L}\p{N}])""")

    fun matchesSpankingTitle(title: String): Boolean {
        val text = catalogueText(title)
        return titleWord.findAll(text).any { matchesSpankingWord(it.value) } ||
            beltStrike.containsMatchIn(text)
    }

    private val russianSlaveForms =
        setOf("русская рабыня", "russian slave", "russian slaves", "русские рабыни")
    private val nudityForms = setOf("голая", "naked", "nude")

    internal val bdsmPornSlutForms = setOf("шлюха", "шлюхи", "slut", "whore")
    internal val bdsmPornPiperForms = setOf("piper", "пайпер", "пайпэр")
    internal val bdsmPornHumiliationForms =
        setOf("унижение", "унижени", "унижения", "унижают", "humiliation", "humiliated")

    // Normalize only complete past-tense forms, never a prefix of a longer word.
    private val pastEnding = Regex("""(?<=[а-яё]{3}л)(?:ась|ись|ось)(?![\p{L}\p{N}_])""")

    fun catalogueText(value: String): String =
        value.lowercase(Locale.ROOT).replace('ё', 'е').replace(pastEnding, "ся")

    fun searchForms(query: String, providerId: String? = null): Set<String> {
        val term = Metadata.clean(query).lowercase(Locale.ROOT)
        if ((providerId == "TubeSafari" || providerId == "RoughXXXTube") && term in nudityForms)
            return nudityForms
        // The Russian catalogue indexes this adjective under its plural form.
        if (
            providerId == "RoughXXXTube" &&
                term in setOf("русская", "русский", "русское", "русские", "russian")
        )
            return setOf("русские", "russian")
        if (providerId == "BdsmPorn") {
            if (term == "русская") return setOf("russian")
            if (term in bdsmPornSlutForms) return bdsmPornSlutForms
            if (term in bdsmPornPiperForms) return bdsmPornPiperForms
            if (term in bdsmPornHumiliationForms) return bdsmPornHumiliationForms
        }
        return russianSlaveForms.takeIf { term in it }.orEmpty()
    }

    private const val TRANSLATION_TTL_MS = 90L * 365 * 86_400_000L
    private const val FAILURE_TTL_MS = 30_000L

    private data class Entry(val time: Long, val value: String?) {
        fun fresh(now: Long) =
            now - time in 0 until (if (value == null) FAILURE_TTL_MS else TRANSLATION_TTL_MS)
    }

    private val cache =
        Collections.synchronizedMap(BoundedMap<String, Entry>(TRANSLATION_CACHE_SIZE))
    private val localPending = mutableSetOf<String>()
    private val workers = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val serviceCooldowns =
        Collections.synchronizedMap(BoundedMap<String, Long>(SERVICE_CACHE_SIZE))

    private fun serviceReady(host: String): Boolean {
        val until = maxOf(serviceCooldowns[host] ?: 0L, shared?.getLong("cooldown.$host", 0L) ?: 0L)
        return System.currentTimeMillis() >= until
    }

    private fun pauseService(host: String, retryAfter: String?) {
        val seconds =
            retryAfter?.trim()?.toLongOrNull()?.coerceIn(1, MAX_COOLDOWN_SECONDS)
                ?: DEFAULT_COOLDOWN_SECONDS
        val prefs = shared
        synchronized(prefs ?: serviceCooldowns) {
            val key = "cooldown.$host"
            val until =
                maxOf(
                    System.currentTimeMillis() + seconds * MILLIS_PER_SECOND,
                    serviceCooldowns[host] ?: 0L,
                    prefs?.getLong(key, 0L) ?: 0L,
                )
            serviceCooldowns[host] = until
            prefs?.edit()?.putLong(key, until)?.apply()
        }
    }

    fun target(query: String): String? {
        val normalized = query.trim().replace(Regex("\\s+"), " ")
        val words = normalized.split(' ')
        if (
            words.size !in 1..MAX_QUERY_WORDS ||
                words.any { !it.matches(Regex("[\\p{L}]+(?:[-'][\\p{L}]+)*")) }
        )
            return null
        return when {
            Regex("[А-Яа-яЁё]").containsMatchIn(normalized) -> "en"
            Regex("[A-Za-z]").containsMatchIn(normalized) -> "ru"
            else -> null
        }
    }

    fun parse(raw: String, target: String): String? {
        val rows =
            try {
                JSONArray(raw).optJSONArray(0)
            } catch (_: Exception) {
                null
            } ?: return null
        val result =
            (0 until rows.length())
                .mapNotNull { rows.optJSONArray(it)?.optString(0) }
                .joinToString("")
                .trim()
        return valid(result, target)
    }

    /** Chrome's translation endpoint uses a different response shape from /single. */
    fun parseCompact(raw: String, target: String): String? {
        val rows =
            try {
                JSONArray(raw)
            } catch (_: Exception) {
                return null
            }
        val result =
            when (val first = rows.opt(0)) {
                is String -> first
                is JSONArray -> first.optString(0)
                else -> return null
            }
        return valid(result.trim(), target)
    }

    private fun valid(result: String, target: String): String? {
        val valid =
            if (target == "ru") Regex("[А-Яа-яЁё]").containsMatchIn(result)
            else
                Regex("[A-Za-z]").containsMatchIn(result) &&
                    !Regex("[А-Яа-яЁё]").containsMatchIn(result)
        return result.takeIf { it.isNotBlank() && valid }
    }

    private val reflexivePast = Regex("[а-яё]+(лась|лся|лись)")
    private val subject =
        Regex("^(?:she|he|they) +(?:(?:got|was|were|had|has|have) +)?", RegexOption.IGNORE_CASE)

    // A lone reflexive verb is often translated as an idiom. Supply its grammatical
    // subject to the translator, then keep just the predicate for the site search.
    suspend fun translated(query: String): String? = searchTranslation(query, ::text)

    suspend fun searchTranslation(
        query: String,
        translate: suspend (String, String) -> String?,
    ): String? {
        val phrase = Metadata.clean(query)
        val language = target(phrase) ?: return null
        val verb = reflexivePast.matchEntire(phrase.lowercase(Locale.ROOT))
        if (verb != null) {
            val pronoun =
                when (verb.groupValues[1]) {
                    "лась" -> "она"
                    "лся" -> "он"
                    else -> "они"
                }
            val sentence =
                translate("$pronoun ${verb.value}", language)?.trim()?.trimEnd('.', '!', '?')
            if (sentence != null && subject.containsMatchIn(sentence)) {
                val predicate = subject.replaceFirst(sentence, "").trim()
                if (target(predicate) == "ru") return predicate
            }
        }
        val fallback = translate(phrase, language)
        return fallback?.takeIf { verb == null || target(it.trimEnd('.', '!', '?')) == "ru" }
    }

    suspend fun text(query: String, target: String): String? =
        cachedText(query, target, ::firstTranslation)

    internal suspend fun cachedText(
        query: String,
        target: String,
        translate: suspend (String, String, String) -> String?,
    ): String? {
        require(target in listOf("ru", "en"))
        val normalized = query.trim().lowercase(Locale.ROOT)
        if (normalized.isBlank()) return null
        val known =
            if (target == "ru") dictionary[normalized]
            else dictionary.entries.firstOrNull { it.value == normalized }?.key
        if (known != null) return known
        val source =
            when {
                target == "en" && Regex("[а-яё]+(?:[\\s'-]+[а-яё]+)*").matches(normalized) -> "ru"
                target == "ru" && Regex("[a-z]+(?:[\\s'-]+[a-z]+)*").matches(normalized) -> "en"
                else -> "auto"
            }
        val key = "$source:$target:$normalized"
        val prefs = shared
        val digest =
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(key.toByteArray())
                .joinToString("", prefix = "v2.") { "%02x".format(it) }
        val pendingKey = "$digest.pending"
        val timeKey = "$digest.time"
        // Each extension has its own class loader. Android returns the same app preferences
        // instance to all of them, so the reservation and result are shared across extensions.
        val lock = prefs ?: cache
        while (true) {
            synchronized(lock) {
                val now = System.currentTimeMillis()
                cache[key]
                    ?.takeIf { it.fresh(now) }
                    ?.let {
                        return it.value
                    }
                if (prefs != null) {
                    val entry = Entry(prefs.getLong(timeKey, 0), prefs.getString(digest, null))
                    if (entry.fresh(now)) {
                        cache[key] = entry
                        return entry.value
                    }
                }
                val start =
                    if (prefs == null) localPending.add(key)
                    else {
                        val reserved = now - prefs.getLong(pendingKey, 0) in 0 until FAILURE_TTL_MS
                        if (!reserved) prefs.edit().putLong(pendingKey, now).apply()
                        !reserved
                    }
                if (start)
                    workers.launch {
                        var value: String? = null
                        try {
                            value = translate(query.trim(), source, target)
                        } finally {
                            synchronized(lock) {
                                val entry = Entry(System.currentTimeMillis(), value)
                                cache[key] = entry
                                if (prefs == null) localPending.remove(key)
                                else {
                                    val edit =
                                        prefs.edit().putLong(timeKey, entry.time).remove(pendingKey)
                                    if (entry.value == null) edit.remove(digest)
                                    else edit.putString(digest, entry.value)
                                    edit.apply()
                                }
                            }
                        }
                    }
            }
            delay(RETRY_DELAY_MS)
        }
    }

    private suspend fun firstTranslation(query: String, source: String, target: String): String? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val sourceLanguage = if (target == "en") "ru" else "en"
        val languagePair = "$sourceLanguage%7C$target"
        val wikidata =
            "https://www.wikidata.org/w/api.php"
                .toHttpUrl()
                .newBuilder()
                .addQueryParameter("action", "wbsearchentities")
                .addQueryParameter("search", query)
                .addQueryParameter("language", sourceLanguage)
                .addQueryParameter("uselang", target)
                .addQueryParameter("format", "json")
                .build()
        val endpoints =
            listOf(
                "https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=$source&tl=$target&q=$encoded",
                "https://api.mymemory.translated.net/get?q=$encoded&langpair=$languagePair",
                "https://translate.googleapis.com/translate_a/single?client=gtx&sl=$source&tl=$target&dt=t&q=$encoded",
                wikidata.toString(),
                "https://translate.google.com/translate_a/single?client=gtx&sl=$source&tl=$target&dt=t&q=$encoded",
            )
        val contextual =
            source == "ru" &&
                query.substringBefore(' ') in setOf("она", "он", "они") &&
                reflexivePast.matches(query.substringAfter(' ', ""))
        val ordered =
            if (contextual)
                endpoints.sortedByDescending {
                    it.startsWith("https://api.mymemory.translated.net/")
                }
            else endpoints
        for (endpoint in ordered) {
            val timeout =
                if (contextual && endpoint == ordered.first()) CONTEXT_TIMEOUT_MS
                else SERVICE_TIMEOUT_MS
            val value =
                RequestLimits.optional(timeout) {
                    val request =
                        Request.Builder()
                            .url(endpoint)
                            .header(
                                "User-Agent",
                                if (endpoint == wikidata.toString()) {
                                    "CloudExtensions/1.0 (https://github.com/lyashkotop/cloudextensions)"
                                } else Network.USER_AGENT,
                            )
                            .header("Accept", "application/json")
                            .build()
                    val host = request.url.host
                    if (!serviceReady(host)) return@optional null
                    val raw =
                        Network.read(request, app.baseClient) { response ->
                            if (response.code == HttpStatus.TOO_MANY_REQUESTS)
                                pauseService(host, response.header("Retry-After"))
                            if (response.isSuccessful) response.body?.string() else null
                        } ?: return@optional null
                    when (request.url.host) {
                        "clients5.google.com" -> parseCompact(raw, target)
                        "api.mymemory.translated.net" -> {
                            val payload = JSONObject(raw)
                            if (
                                payload.optInt("responseStatus") != HttpStatus.OK ||
                                    payload.optBoolean("quotaFinished")
                            )
                                null
                            else
                                valid(
                                    payload
                                        .optJSONObject("responseData")
                                        ?.optString("translatedText")
                                        .orEmpty(),
                                    target,
                                )
                        }
                        "www.wikidata.org" -> parseWikidata(raw, query, sourceLanguage, target)
                        else -> parse(raw, target)
                    }
                }
            if (value != null && !value.equals(query, ignoreCase = true)) return value
        }
        return null
    }

    fun parseWikidata(raw: String, query: String, source: String, target: String): String? {
        val results =
            runCatching { JSONObject(raw).optJSONArray("search") }.getOrNull() ?: return null
        for (i in 0 until results.length()) {
            val entry = results.optJSONObject(i) ?: continue
            val match = entry.optJSONObject("match") ?: continue
            val label = entry.optJSONObject("display")?.optJSONObject("label") ?: continue
            if (
                match.optString("language") == source &&
                    match.optString("text").equals(query, ignoreCase = true) &&
                    label.optString("language") == target
            )
                valid(label.optString("value"), target)?.let {
                    return it
                }
        }
        return null
    }
}

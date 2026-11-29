package com.cloudextensions.russian

import java.net.URLEncoder
import com.lagradost.cloudstream3.app
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.delay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import java.util.Locale

object Translation {
    @Volatile private var shared:SharedPreferences?=null
    fun configure(context:Context){shared=context.applicationContext.getSharedPreferences("cloudextensions-translations",Context.MODE_PRIVATE)}
    private val dictionary=mapOf("girlfriend" to "подруга","girlfriends" to "подруги","bdsm" to "бдсм","training" to "обучение","guy" to "парень","woman" to "женщина","girl" to "девушка","man" to "мужчина","mother" to "мать","mom" to "мама","aunt" to "тётя","lesbian" to "лесбиянка","lesbians" to "лесбиянки","spanking" to "порка","two words" to "два слова", "russian slaves" to "русские рабыни", "russian slave" to "русская рабыня", "slave" to "рабыня")
    private val offlineSearch = mapOf(
        "nurse" to "медсестра", "nurses" to "медсестры", "medical nurse" to "медицинская сестра",
        "doctor" to "врач", "hospital" to "больница", "student" to "студентка",
        "students" to "студентки", "teacher" to "учительница", "office" to "офис",
        "neighbor" to "соседка", "maid" to "горничная", "secretary" to "секретарша",
        "bride" to "невеста", "wife" to "жена", "couple" to "пара",
        "massage" to "массаж", "costume" to "костюм", "uniform" to "форма",
        "interview" to "собеседование", "party" to "вечеринка", "hotel" to "отель",
        "shower" to "душ", "outdoors" to "на улице", "beach" to "пляж",
    )
    private val offlineSearchEnglish = offlineSearch.entries.associate { (en, ru) -> ru to en }
    private val searchGroups = listOf(
        setOf("домашка", "домашнее", "любительское", "homemade", "amateur", "amateurs"),
        setOf("бдсм", "bdsm"),
        setOf("анал", "анальный секс", "anal", "anal sex"),
        setOf("порка", "spanking", "whipping", "whipped"),
        setOf("связывание", "бондаж", "bondage"),
        setOf("фетиш", "fetish"),
        setOf("лесби", "лесбиянки", "lesbian", "lesbians"),
        setOf("милф", "milf", "milfs"),
        setOf("групповое", "групповой секс", "group sex"),
        setOf("унижение", "humiliation", "унижения", "унижают", "humiliated"),
    )
    private val genreQualifiers = Regex("""(?iu)^(?:порно|видео|porn|videos?) +| +(?:порно|видео|porn|videos?)$""")

    fun searchAliases(query: String): Set<String> {
        val label = Metadata.clean(query.replace('-', ' ').replace('_', ' ')).lowercase(Locale.ROOT)
        val term = genreQualifiers.replace(genreQualifiers.replace(label, ""), "")
        val canonical = when (term) {
            "home made", "real homemade", "русское домашнее", "russian homemade" -> "homemade"
            "анальное", "анальный", "анал секс" -> "анал"
            "унижени" -> "унижение"
            else -> term
        }
        return searchGroups.firstOrNull { canonical in it }.orEmpty()
    }
    private val russianSlaveForms = setOf("русская рабыня", "russian slave", "russian slaves", "русские рабыни")
    private val nurseForms = setOf("nurse", "nurses", "медсестра", "медсестры", "медсёстры")
    internal val bdsmPornSlutForms = setOf("шлюха", "шлюхи", "slut", "whore")
    internal val bdsmPornPiperForms = setOf("piper", "пайпер", "пайпэр")

    internal fun searchForms(query: String, providerId: String? = null): Set<String> {
        val term = Metadata.clean(query).lowercase(Locale.ROOT)
        if (term == "русская") return setOf("russian")
        if (term in nurseForms) return nurseForms
        if (providerId == "BdsmPorn" && term in bdsmPornSlutForms) return bdsmPornSlutForms
        if (providerId == "BdsmPorn" && term in bdsmPornPiperForms) return bdsmPornPiperForms
        return russianSlaveForms.takeIf { term in it }.orEmpty()
    }

    private val cache = TranslationCache()
    fun target(query: String): String? {
        val normalized=query.trim().replace(Regex("\\s+")," ")
        val words=normalized.split(' ')
        if(words.size !in 1..3 || words.any{!it.matches(Regex("[\\p{L}]+(?:[-'][\\p{L}]+)*"))})return null
        return when {
            Regex("[А-Яа-яЁё]").containsMatchIn(normalized)->"en"
            Regex("[A-Za-z]").containsMatchIn(normalized)->"ru"
            else->null
        }
    }
    fun parse(raw: String,target: String): String? {
        val rows=try { JSONArray(raw).optJSONArray(0) }catch(_:Exception){null} ?: return null
        val result=(0 until rows.length()).mapNotNull { rows.optJSONArray(it)?.optString(0) }.joinToString("").trim()
        return valid(result,target)
    }
    /** Chrome's translation endpoint uses a different response shape from /single. */
    fun parseCompact(raw:String,target:String):String? {
        val rows=try { JSONArray(raw) }catch(_:Exception){return null}
        val result=when(val first=rows.opt(0)) {
            is String->first
            is JSONArray->first.optString(0)
            else->return null
        }
        return valid(result.trim(),target)
    }
    private fun valid(result:String,target:String):String? {
        val valid=if(target=="ru")Regex("[А-Яа-яЁё]").containsMatchIn(result) else Regex("[A-Za-z]").containsMatchIn(result)&&!Regex("[А-Яа-яЁё]").containsMatchIn(result)
        return result.takeIf { it.isNotBlank()&&valid }
    }
    suspend fun translated(query:String):String? {
        val phrase = Metadata.clean(query)
        val target = target(phrase) ?: return null
        val normalized = phrase.lowercase(Locale.ROOT).replace('ё', 'е')
        val known = if (target == "en") offlineSearchEnglish[normalized] else offlineSearch[normalized]
        return known ?: text(phrase, target)
    }
    suspend fun text(query:String,target:String):String? {
        require(target in listOf("ru","en"))
        if(query.isBlank())return null
        val normalized=query.trim().lowercase(Locale.ROOT)
        val known=if(target=="ru")dictionary[normalized] else dictionary.entries.firstOrNull{it.value==normalized}?.key
        if(known!=null)return known
        val source = if (target == "en" && Regex("[а-яё]+(?:[\\s'-]+[а-яё]+)*").matches(normalized)) "ru" else "auto"
        val key = "$source:$target:$normalized"
        return cache.resolve(key, shared) {
            val encoded=URLEncoder.encode(query,"UTF-8")
            val languagePair = if (target == "en") "ru%7Cen" else "en%7Cru"
            val endpoints = listOf(
                Endpoint("https://clients5.google.com/translate_a/t?client=dict-chrome-ex&sl=$source&tl=$target&q=$encoded", Format.COMPACT),
                Endpoint("https://api.mymemory.translated.net/get?q=$encoded&langpair=$languagePair", Format.MY_MEMORY),
                Endpoint("https://translate.googleapis.com/translate_a/single?client=gtx&sl=$source&tl=$target&dt=t&q=$encoded", Format.GOOGLE),
                Endpoint("https://translate.google.com/translate_a/single?client=gtx&sl=$source&tl=$target&dt=t&q=$encoded", Format.GOOGLE),
            )
            firstTranslation(endpoints, query, target)
        }
    }
    internal enum class Format { COMPACT, GOOGLE, MY_MEMORY }
    internal data class Endpoint(val url: String, val format: Format)

    internal suspend fun firstTranslation(endpoints: List<Endpoint>, query: String, target: String): String? = coroutineScope {
        val results = Channel<String?>(endpoints.size)
        val workers = endpoints.mapIndexed { index, endpoint ->
            launch {
                if (index > 0) delay(index * 200L)
                val translation = RequestLimits.optional(3000) {
                    val request = Request.Builder().url(endpoint.url)
                        .header("User-Agent", Network.USER_AGENT)
                        .header("Accept", "application/json").build()
                    val raw = Network.read(request, app.baseClient) { response ->
                        if (response.isSuccessful) response.body?.string() else null
                    } ?: return@optional null
                    when (endpoint.format) {
                        Format.COMPACT -> parseCompact(raw, target)
                        Format.MY_MEMORY -> {
                            val payload = JSONObject(raw)
                            if (payload.optInt("responseStatus") != 200 || payload.optBoolean("quotaFinished") ||
                                payload.optString("responseDetails").isNotBlank()
                            ) null
                            else valid(payload.optJSONObject("responseData")?.optString("translatedText").orEmpty(), target)
                        }
                        Format.GOOGLE -> parse(raw, target)
                    }
                }
                results.send(translation?.takeUnless { it.equals(query, ignoreCase = true) })
            }
        }
        try {
            repeat(workers.size) { results.receive()?.let { return@coroutineScope it } }
            null
        } finally {
            workers.forEach { it.cancel() }
        }
    }

}

/** CloudStream can load one copy per extension. SharedPreferences supplies the host-process lock. */
internal class TranslationCache {
    private data class Result(val expiresAt: Long, val value: String?)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val results = BoundedMap<String, Result>(256)
    private val running = mutableMapOf<String, Deferred<String?>>()

    suspend fun resolve(key: String, prefs: SharedPreferences?, fetch: suspend () -> String?): String? {
        val task = synchronized(running) {
            results[key]?.takeIf { it.expiresAt > System.currentTimeMillis() }?.let { return it.value }
            running[key] ?: scope.async {
                val result = if (prefs == null) newResult(fetch()) else sharedResult(key, prefs, fetch)
                synchronized(running) { results[key] = result }
                result.value
            }.also { request ->
                running[key] = request
                request.invokeOnCompletion {
                    synchronized(running) { if (running[key] === request) running.remove(key) }
                }
            }
        }
        // Cancellation belongs to the caller. A different plugin may still need the translation.
        return task.await()
    }

    private suspend fun sharedResult(key: String, prefs: SharedPreferences, fetch: suspend () -> String?): Result {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(key.toByteArray()).joinToString("") { "%02x".format(it) }
        val pending = "$digest.pending"
        val deadline = System.nanoTime() + 12_000_000_000L
        var lease = 0L
        while (true) {
            val acquired = synchronized(prefs) {
                val now = System.currentTimeMillis()
                val value = prefs.getString(digest, null)
                val expiresAt = prefs.getLong("$digest.time", 0L) + SUCCESS_TTL
                if (value != null && expiresAt > now) return Result(expiresAt, value)
                val stamp = prefs.getLong(pending, 0L)
                if (stamp < -now) return Result(-stamp, null)
                lease = now
                (stamp <= now - LEASE_MS).also { free ->
                    if (free) prefs.edit().putLong(pending, lease).apply()
                }
            }
            if (acquired) break
            if (System.nanoTime() >= deadline) return newResult(null)
            delay(50)
        }
        var result: Result? = null
        try {
            return newResult(fetch()).also { result = it }
        } finally {
            val completed = result
            synchronized(prefs) {
                if (prefs.getLong(pending, 0L) == lease) {
                    val edit = prefs.edit()
                    if (completed?.value != null) {
                        edit.putString(digest, completed.value).putLong("$digest.time", completed.expiresAt - SUCCESS_TTL)
                        edit.remove(pending)
                    } else if (completed != null) {
                        edit.putLong(pending, -completed.expiresAt)
                    } else edit.remove(pending)
                    edit.apply()
                }
            }
            if (completed != null && completed.value == null) scope.launch {
                delay(FAILURE_TTL)
                synchronized(prefs) {
                    if (prefs.getLong(pending, 0L) == -completed.expiresAt) prefs.edit().remove(pending).apply()
                }
            }
        }
    }

    private fun newResult(value: String?) =
        Result(System.currentTimeMillis() + if (value == null) FAILURE_TTL else SUCCESS_TTL, value)

    private companion object {
        const val SUCCESS_TTL = 86_400_000L
        const val FAILURE_TTL = 10_000L
        const val LEASE_MS = 11_000L
    }
}

package android.content

import java.io.File

/** Minimal JVM context for loading the real extension entry point in the network audit. */
class Context(private val preferences: Map<Pair<String, Int>, SharedPreferences> = emptyMap()) {
    val applicationContext: Context
        get() = this

    val cacheDir: File?
        get() = null

    fun getSharedPreferences(name: String, mode: Int): SharedPreferences? =
        preferences[name to mode]
}

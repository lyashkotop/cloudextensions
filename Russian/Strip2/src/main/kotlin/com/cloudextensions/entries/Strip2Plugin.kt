package com.cloudextensions.entries

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.example.websites.Strip2Provider
import com.example.websites.Strip2LibraryCovers
import com.cloudextensions.russian.ImagePrefetch
import com.cloudextensions.russian.Translation

@CloudstreamPlugin
class Strip2Plugin: Plugin() {
    override fun load(context: Context) {
        ImagePrefetch.configure(context)
        Translation.configure(context)
        val provider = Strip2Provider().apply { name = "1. Strip2" }
        registerMainAPI(Strip2LibraryCovers(provider, context.filesDir))
    }
}

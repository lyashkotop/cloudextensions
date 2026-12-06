package com.cloudextensions.entries

import android.content.Context
import com.cloudextensions.russian.ImagePrefetch
import com.cloudextensions.russian.NoodleHostCoverCache
import com.cloudextensions.russian.ReliableProvider
import com.cloudextensions.russian.Translation
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.lagradost.NoodleMagazineProvider

@CloudstreamPlugin
class NoodleMagazinePlugin: Plugin() {
    override fun load(context: Context) {
        ImagePrefetch.configure(context)
        NoodleHostCoverCache.configure(context)
        Translation.configure(context)
        val provider = NoodleMagazineProvider().apply { name = "1. Noodle Magazine" }
        registerMainAPI(ReliableProvider(provider, "NoodleMagazine"))
    }
}

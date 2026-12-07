package com.cloudextensions.entries

import android.content.Context
import com.cloudextensions.russian.ImagePrefetch
import com.cloudextensions.russian.NoodleSearchPosters
import com.cloudextensions.russian.Translation
import com.lagradost.NoodleMagazineProvider
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class NoodleMagazinePlugin : Plugin() {
    override fun load(context: Context) {
        ImagePrefetch.configure(context)
        Translation.configure(context)
        val provider = NoodleMagazineProvider().apply { name = "1. Noodle Magazine" }
        registerMainAPI(NoodleSearchPosters(provider))
    }
}

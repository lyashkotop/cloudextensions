package com.cloudextensions.entries

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.watchuu.beeg.BeegProvider

@CloudstreamPlugin
class BeegPlugin : Plugin() {
    override fun load(context: Context) {
        com.cloudextensions.russian.ImagePrefetch.configure(context)
        com.cloudextensions.russian.Translation.configure(context)
        registerMainAPI(
            com.cloudextensions.russian.ReliableProvider(
                com.cloudextensions.russian.AdaptedProvider(
                    BeegProvider().apply { name = "3. Beeg.porn" }
                ),
                "Beeg",
            )
        )
    }
}

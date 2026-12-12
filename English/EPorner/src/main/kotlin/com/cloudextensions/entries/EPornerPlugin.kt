package com.cloudextensions.entries

import android.content.Context
import com.byayzen.EPorner
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class EPornerPlugin : Plugin() {
    override fun load(context: Context) {
        com.cloudextensions.russian.ImagePrefetch.configure(context)
        com.cloudextensions.russian.Translation.configure(context)
        registerMainAPI(
            com.cloudextensions.russian.ReliableProvider(
                com.cloudextensions.russian.AdaptedProvider(
                    EPorner().apply { name = "3. EPorner" }
                ),
                "EPorner",
            )
        )
    }
}

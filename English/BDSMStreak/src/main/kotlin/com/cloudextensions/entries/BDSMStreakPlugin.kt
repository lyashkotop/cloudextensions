package com.cloudextensions.entries

import android.content.Context
import com.cloudextensions.sites.BDSMStreakProvider
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class BDSMStreakPlugin : Plugin() {
    override fun load(context: Context) {
        com.cloudextensions.russian.ImagePrefetch.configure(context)
        com.cloudextensions.russian.Translation.configure(context)
        registerMainAPI(
            com.cloudextensions.russian.ReliableProvider(
                BDSMStreakProvider().apply { name = "3. BDSM Streak" }
            )
        )
    }
}

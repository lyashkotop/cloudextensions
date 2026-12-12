package com.cloudextensions.entries

import android.content.Context
import com.lagradost.VideoHubProvider
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class PornVideosPlugin : Plugin() {
    override fun load(context: Context) {
        com.cloudextensions.russian.ImagePrefetch.configure(context)
        com.cloudextensions.russian.Translation.configure(context)
        registerMainAPI(
            com.cloudextensions.russian.ReliableProvider(
                VideoHubProvider().apply { name = "3. PornVideos.rs" }
            )
        )
    }
}

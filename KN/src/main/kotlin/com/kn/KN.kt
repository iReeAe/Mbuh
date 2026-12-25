
package com.kn

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*

class KN : MainAPI() {
    override var name = "KN"
    override var mainUrl = "https://anilist.co"
    override var lang = "id"

    override val hasMainPage = false

    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.OVA,
        TvType.Movie
    )

    override suspend fun search(
        query: String
    ): List<SearchResponse> {
        return emptyList()
    }

    override suspend fun load(
        url: String
    ): LoadResponse? {
        return null
    }
}

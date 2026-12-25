
package com.kn

import com.lagradost.cloudstream3.*

class KNProvider : MainAPI() {

    override var name = "KN"
    override var mainUrl = "https://v9.kuramanime.blog"
    override var lang = "id"

    override val hasMainPage = false

    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.Movie,
        TvType.OVA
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

package com.kuramanime

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.LoadResponse.Companion.addTrailer
import com.lagradost.api.Log
import com.lagradost.cloudstream3.utils.*
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import kotlinx.coroutines.CancellationException
import kotlin.random.Random

class Kuramanime : MainAPI() {
    override var mainUrl = "https://v9.kuramanime.blog"
    override var name = "Kuramanime🥱"
    override var lang = "id"
    override val hasMainPage = true
    override val hasDownloadSupport = true

    override val supportedTypes = setOf(
        TvType.Anime,
        TvType.AnimeMovie,
        TvType.OVA,
    )

    override val mainPage = mainPageOf(
        "quick/ongoing?order_by=updated" to "Sedang Tayang",
        "quick/finished?order_by=updated" to "Selesai Tayang",
        "quick/movie?order_by=updated" to "Movie",
    )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val separator = if (request.data.contains("?")) "&" else "?"
        val document = app.get("$mainUrl/${request.data}$separator&page=$page").document
        val home = document.select("div.product__item").mapNotNull { card ->
            card.toSearchResult()
        }
        return newHomePageResponse(
            HomePageList(request.name, home),
            hasNext = document.selectFirst("a.page__link i.fa-angle-right") != null
        )
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val document = app.get("$mainUrl/anime?search=$query&order_by=updated").document
        return document.select("div.product__item").mapNotNull { it.toSearchResult() }
    }

    override suspend fun load(url: String): LoadResponse {
        val fixedUrl = normalizeAnimeUrl(url)
        val document = app.get(fixedUrl).document

        val title = document.selectFirst("div.anime__details__title h3")
            ?.text()
            ?.trim()
            ?.ifBlank { null }
            ?: throw ErrorLoadingException("Missing title")
        val altTitle = document.selectFirst("div.anime__details__title > span")
            ?.text()
            ?.trim()
            ?.ifBlank { null }
        val poster = document.selectFirst("div.anime__details__pic")
            ?.attr("data-setbg")
            ?.let(::fixUrlNull)
            ?: document.selectFirst("meta[property=og:image]")?.attr("content")

        val rows = document.select("div.anime__details__widget li")
        fun rowValue(label: String): String? {
            return rows.firstOrNull {
                it.selectFirst("span")?.text()?.equals("$label:", true) == true
            }?.select("div.col-9")
                ?.text()
                ?.replace("\\s+".toRegex(), " ")
                ?.trim()
                ?.ifBlank { null }
        }

        val typeText = rowValue("Tipe")
        val statusText = rowValue("Status")
        val year = rowValue("Tayang")
            ?.let { Regex("(19|20)\\d{2}").find(it)?.value?.toIntOrNull() }
            ?: rowValue("Musim")
                ?.let { Regex("(19|20)\\d{2}").find(it)?.value?.toIntOrNull() }
        val plot = document.selectFirst("#synopsisField")
            ?.text()
            ?.trim()
            ?.ifBlank { null }
        val tags = buildList {
            addAll(
                rows.firstOrNull {
                    it.selectFirst("span")?.text()?.equals("Genre:", true) == true
                }?.select("div.col-9 a")
                    ?.map { it.text().trim().trimEnd(',') }
                    .orEmpty()
            )
            addAll(
                rows.firstOrNull {
                    it.selectFirst("span")?.text()?.equals("Tema:", true) == true
                }?.select("div.col-9 a")
                    ?.map { it.text().trim().trimEnd(',') }
                    .orEmpty()
            )
        }.filter { it.isNotBlank() }.distinct()

        val score = rowValue("Skor")
            ?.replace(",", ".")
            ?.toDoubleOrNull()
            ?.let { Score.from10(it) }
        val showStatus = when {
            statusText?.contains("Sedang Tayang", true) == true -> ShowStatus.Ongoing
            statusText.isNullOrBlank() -> null
            else -> ShowStatus.Completed
        }
        val tvType = getType(typeText)
        val episodes = extractEpisodes(fixedUrl, document)
        val trailer = document.selectFirst("iframe[src*=\"youtube.com\"], iframe[src*=\"youtu.be\"]")
            ?.attr("src")

        return if (tvType == TvType.AnimeMovie && episodes.isNotEmpty()) {
            newMovieLoadResponse(title, episodes.first().data, TvType.AnimeMovie, episodes.first().data) {
                posterUrl = poster
                backgroundPosterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = score
                addTrailer(trailer)
            }
        } else {
            newAnimeLoadResponse(title, fixedUrl, tvType) {
                posterUrl = poster
                backgroundPosterUrl = poster
                this.plot = plot
                this.year = year
                this.tags = tags
                this.score = score
                this.showStatus = showStatus
                this.engName = altTitle
                addEpisodes(DubStatus.Subbed, episodes)
                addTrailer(trailer)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val episodeUrl = data.substringBefore("?")
        val siteUrl = Regex("""^https?://[^/]+""").find(episodeUrl)?.value ?: mainUrl
        val referer = episodeUrl.ifBlank { "$siteUrl/" }
        val emitted = linkedSetOf<String>()
        val processedEmbeds = linkedSetOf<String>()
        val knownEmbedDomains = setOf(
            "kuramadrive.com",
            "linkbox.to",
            "streamhide.to",
            "nyomo.my.id",
            "sunrong.my.id",
            "kurama.rpmvip.com",
            "myvidplay.com",
            "bysezejataos.com",
            "playmogo.com",
        )

        fun isKnownEmbedUrl(url: String): Boolean {
            val host = Regex("""^https?://([^/:?#]+)""")
                .find(url)
                ?.groupValues
                ?.getOrNull(1)
                ?.lowercase()
                ?: return false
            return knownEmbedDomains.any { host == it || host.endsWith(".$it") }
        }

        suspend fun extractEmbed(url: String, serverName: String) {
            if (url.isBlank() || !processedEmbeds.add(url)) return
            val before = emitted.size
            try {
                KuramanimeExtractors.loadKnownExtractor(
                    url = url,
                    referer = referer,
                    subtitleCallback = subtitleCallback,
                    callback = { link ->
                        if (emitted.add(link.url)) callback(link)
                    },
                )
                if (emitted.size == before) {
                    Log.e("Kuramanime", "$serverName extractor returned no playable links")
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Log.e("Kuramanime", "$serverName extractor failed: ${error.message}")
            }
        }

        suspend fun extractEmbeds(document: Document, serverName: String) {
            document.select("iframe[src], embed[src]").forEach { embed ->
                val embedUrl = embed.attr("abs:src").ifBlank {
                    fixUrlNull(embed.attr("src")).orEmpty()
                }
                extractEmbed(embedUrl, serverName)
            }
        }

        fun extractQuality(text: String): Int? {
            return Regex("""\b(2160|1440|1080|720|576|480|360|240)\b""")
                .find(text)
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()
        }

        suspend fun emitLink(
            url: String,
            name: String = "Kuramanime Auto",
            quality: Int? = null,
            type: ExtractorLinkType? = null,
        ) {
            if (url.isBlank() || !emitted.add(url)) return
            val resolvedType = type ?: if (url.contains(".m3u8", true)) {
                ExtractorLinkType.M3U8
            } else {
                ExtractorLinkType.VIDEO
            }
            callback.invoke(
                newExtractorLink(
                    source = "Kuramanime",
                    name = name,
                    url = url,
                    type = resolvedType
                ) {
                    this.quality = quality ?: Qualities.Unknown.value
                    this.referer = referer
                    headers = mapOf(
                        "Referer" to referer,
                        "Origin" to siteUrl,
                    )
                }
            )
        }

        suspend fun extractFromDocument(document: Document, serverName: String = "Kuramanime") {
            document.select("#player[data-hls-src], video#player[data-hls-src], video[data-hls-src], [data-hls-src]")
                .forEach { player ->
                    val hlsUrl = player.attr("abs:data-hls-src")
                        .ifBlank { fixUrlNull(player.attr("data-hls-src")).orEmpty() }
                    emitLink(
                        url = hlsUrl,
                        name = "$serverName HLS",
                        type = ExtractorLinkType.M3U8
                    )
                }

            document.select("video#player source[src], video source[src]").forEach { source ->
                val videoUrl = source.attr("abs:src").ifBlank { source.attr("src") }
                val quality = source.attr("size").toIntOrNull()
                    ?: extractQuality("${source.id()} ${source.attr("label")} ${source.attr("title")} ${source.attr("res")}")
                emitLink(
                    url = videoUrl,
                    name = "$serverName ${quality ?: "Auto"}${if (quality != null) "p" else ""}",
                    quality = quality
                )
            }

            document.selectFirst("video#player[src], video[src], #player[src]")?.attr("abs:src")
                ?.takeIf { it.isNotBlank() }
                ?.let { videoUrl ->
                    emitLink(videoUrl)
                }

            document.select("[data-src], [data-url]").forEach { element ->
                listOf("data-src", "data-url").forEach { attr ->
                    val mediaUrl = element.attr("abs:$attr")
                        .ifBlank { fixUrlNull(element.attr(attr)).orEmpty() }
                    if (mediaUrl.contains(".m3u8", true) || mediaUrl.contains(".mp4", true)) {
                        val quality = extractQuality("${element.text()} ${element.className()} ${element.id()} $mediaUrl")
                        emitLink(
                            url = mediaUrl,
                            name = "$serverName ${quality ?: "Auto"}${if (quality != null) "p" else ""}",
                            quality = quality
                        )
                    } else if (isKnownEmbedUrl(mediaUrl)) {
                        extractEmbed(mediaUrl, serverName)
                    }
                }
            }

            document.select("a[href]").forEach { anchor ->
                val mediaUrl = anchor.attr("abs:href")
                    .ifBlank { fixUrlNull(anchor.attr("href")).orEmpty() }
                if (mediaUrl.contains(".m3u8", true) || mediaUrl.contains(".mp4", true)) {
                    val quality = extractQuality("${anchor.text()} ${anchor.className()} $mediaUrl")
                    emitLink(
                        url = mediaUrl,
                        name = "$serverName ${quality ?: "Direct"}${if (quality != null) "p" else ""}",
                        quality = quality
                    )
                } else if (isKnownEmbedUrl(mediaUrl) || mediaUrl.contains("dropbox", true)) {
                    extractEmbed(mediaUrl, serverName)
                }
            }
        }

        suspend fun extractFromText(body: String, serverName: String = "Kuramanime") {
            val normalized = body.replace("\\/", "/")
            Regex("""https?://[^"'\\s<]+(?:\.m3u8|\.mp4)[^"'\\s<]*""")
                .findAll(normalized)
                .map { it.value }
                .distinct()
                .forEach { mediaUrl ->
                    val quality = extractQuality(mediaUrl)
                    emitLink(
                        url = mediaUrl,
                        name = "$serverName ${quality ?: "Direct"}${if (quality != null) "p" else ""}",
                        quality = quality,
                        type = if (mediaUrl.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    )
                }
        }

        fun mergeCookies(target: MutableMap<String, String>, cookies: Map<String, String>) {
            if (cookies.isEmpty()) return
            target.putAll(cookies)
        }

        fun buildAuthRoute(prefix: String, route: String): String {
            val cleanPrefix = prefix.trim().trim('/')
            val cleanRoute = route.trim().trimStart('/')
            return when {
                cleanPrefix.isBlank() -> "$siteUrl/$cleanRoute"
                cleanRoute.isBlank() -> "$siteUrl/$cleanPrefix"
                else -> "$siteUrl/$cleanPrefix/$cleanRoute"
            }
        }

        fun randomRequestId(length: Int = 6): String {
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            return buildString(length) {
                repeat(length) {
                    append(alphabet[Random.nextInt(alphabet.length)])
                }
            }
        }

        suspend fun fetchPageToken(
            authUrl: String,
            headers: Map<String, String>,
            cookieJar: Map<String, String>,
        ): String {
            fun String.looksLikeHtml(): Boolean {
                val trimmed = trimStart()
                return trimmed.startsWith("<!DOCTYPE", true) || trimmed.startsWith("<html", true)
            }

            suspend fun attempt(extraHeaders: Map<String, String> = emptyMap()): String {
                return app.get(
                    authUrl,
                    headers = headers + extraHeaders,
                    referer = "$siteUrl/",
                    cookies = cookieJar,
                ).text.trim()
            }

            fun parseToken(response: String): String? {
                if (response.isBlank() || response.looksLikeHtml()) return null
                return Regex(""""token"\s*:\s*"([^"]+)"""")
                    .find(response)
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.takeIf { it.isNotBlank() }
                    ?: response
                        .removeSurrounding("\"")
                        .takeIf { it.isNotBlank() && !it.startsWith("{") }
            }

            parseToken(attempt())?.let { return it }

            parseToken(attempt(
                mapOf(
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "text/plain,*/*",
                )
            ))?.let { return it }

            throw ErrorLoadingException("Missing page token")
        }

        val nativeResolved = try {
            val pageResponse = app.get(episodeUrl, referer = "$siteUrl/")
            val cookieJar = linkedMapOf<String, String>()
            mergeCookies(cookieJar, pageResponse.cookies)

            val document = runCatching { pageResponse.document }.getOrElse {
                Jsoup.parse(pageResponse.text, episodeUrl)
            }
            val csrfToken = document.selectFirst("meta[name=csrf-token]")?.attr("content")
                ?.takeIf { it.isNotBlank() }
                ?: throw ErrorLoadingException("Missing CSRF token")

            val keepAliveUrl = document.selectFirst("#keepAliveTokenRoute")?.attr("value")
                ?.ifBlank { null }
                ?: "$siteUrl/misc/token/keep-alive"
            val checkEpisodeUrl = document.selectFirst("#checkEp")?.attr("value")
                ?.ifBlank { null }
                ?: "${episodeUrl.trimEnd('/')}/check-episode"
            val routeScriptName = document.selectFirst("div.col-lg-12.mt-3[data-kk]")?.attr("data-kk")
                ?.ifBlank { null }
                ?: document.selectFirst("[data-kk]")?.attr("data-kk")
                ?.trim()
                ?.ifBlank { null }
            val availableServers = document.select("select#changeServer option[value]")
                .mapNotNull { option ->
                    val value = option.attr("value").trim().ifBlank { return@mapNotNull null }
                    val label = option.text()
                        .replace("\\s+".toRegex(), " ")
                        .trim()
                        .ifBlank { value }
                    ServerOption(value, label)
                }
                .distinctBy { it.value.lowercase() }
            val preferredServerNames = listOf(
                "kuramadrive",
                "linkbox",
                "streamhide",
                "nyomo",
                "sunrong",
            )
            fun serverPriority(server: ServerOption): Int {
                val normalizedName = "${server.value} ${server.label}"
                    .filter { it.isLetterOrDigit() }
                    .lowercase()
                return preferredServerNames.indexOfFirst { normalizedName.contains(it) }
                    .takeIf { it >= 0 }
                    ?: preferredServerNames.size
            }
            val serverOptions = availableServers
                .sortedBy(::serverPriority)
                .ifEmpty { listOf(ServerOption("kuramadrive", "Kuramadrive")) }

            val jsEnv = when {
                !routeScriptName.isNullOrBlank() -> {
                    app.get(
                        "$siteUrl/assets/js/$routeScriptName.js",
                        referer = episodeUrl,
                        cookies = cookieJar,
                    ).also { mergeCookies(cookieJar, it.cookies) }.text
                }
                else -> {
                    val arcSignalUrl = document.select("script[src]")
                        .firstOrNull { it.attr("src").contains("arc-signal", true) }
                        ?.attr("abs:src")
                        ?.ifBlank { null }
                        ?: throw ErrorLoadingException("Missing arc-signal JS")
                    val arcSignalText = app.get(
                        arcSignalUrl,
                        referer = episodeUrl,
                        cookies = cookieJar,
                    ).also { mergeCookies(cookieJar, it.cookies) }.text
                    val parsedScriptName = Regex("f=\"([A-Za-z0-9]+)\"")
                        .find(arcSignalText)
                        ?.groupValues
                        ?.getOrNull(1)
                        ?: throw ErrorLoadingException("Missing daily JS variable route")
                    app.get(
                        "$siteUrl/assets/js/$parsedScriptName.js",
                        referer = episodeUrl,
                        cookies = cookieJar,
                    ).also { mergeCookies(cookieJar, it.cookies) }.text
                }
            }

            val envMap = parseJsEnv(jsEnv)
            val prefixAuth = envMap["MIX_PREFIX_AUTH_ROUTE_PARAM"]
                ?: throw ErrorLoadingException("Missing auth prefix")
            val authRoute = envMap["MIX_AUTH_ROUTE_PARAM"]
                ?: throw ErrorLoadingException("Missing r("size").toIntOrNull()
                    ?: extractQuality("${source.id()} ${source.attr("label")} ${source.attr("title")} ${source.attr("res")}")
                emitLink(
                    url = videoUrl,
                    name = "$serverName ${quality ?: "Auto"}${if (quality != null) "p" else ""}",
                    quality = quality
                )
            }

            document.selectFirst("video#player[src], video[src], #player[src]")?.attr("abs:src")
                ?.takeIf { it.isNotBlank() }
                ?.let { videoUrl ->
                    emitLink(videoUrl)
                }

            document.select("[data-src], [data-url]").forEach { element ->
                listOf("data-src", "data-url").forEach { attr ->
                    val mediaUrl = element.attr("abs:$attr")
                        .ifBlank { fixUrlNull(element.attr(attr)).orEmpty() }
                    if (mediaUrl.contains(".m3u8", true) || mediaUrl.contains(".mp4", true)) {
                        val quality = extractQuality("${element.text()} ${element.className()} ${element.id()} $mediaUrl")
                        emitLink(
                            url = mediaUrl,
                            name = "$serverName ${quality ?: "Auto"}${if (quality != null) "p" else ""}",
                            quality = quality
                        )
                    } else if (isKnownEmbedUrl(mediaUrl)) {
                        extractEmbed(mediaUrl, serverName)
                    }
                }
            }

            document.select("a[href]").forEach { anchor ->
                val mediaUrl = anchor.attr("abs:href")
                    .ifBlank { fixUrlNull(anchor.attr("href")).orEmpty() }
                if (mediaUrl.contains(".m3u8", true) || mediaUrl.contains(".mp4", true)) {
                    val quality = extractQuality("${anchor.text()} ${anchor.className()} $mediaUrl")
                    emitLink(
                        url = mediaUrl,
                        name = "$serverName ${quality ?: "Direct"}${if (quality != null) "p" else ""}",
                        quality = quality
                    )
                } else if (isKnownEmbedUrl(mediaUrl) || mediaUrl.contains("dropbox", true)) {
                    extractEmbed(mediaUrl, serverName)
                }
            }
        }

        suspend fun extractFromText(body: String, serverName: String = "Kuramanime") {
            val normalized = body.replace("\\/", "/")
            Regex("""https?://[^"'\\s<]+(?:\.m3u8|\.mp4)[^"'\\s<]*""")
                .findAll(normalized)
                .map { it.value }
                .distinct()
                .forEach { mediaUrl ->
                    val quality = extractQuality(mediaUrl)
                    emitLink(
                        url = mediaUrl,
                        name = "$serverName ${quality ?: "Direct"}${if (quality != null) "p" else ""}",
                        quality = quality,
                        type = if (mediaUrl.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    )
                }
        }

        fun mergeCookies(target: MutableMap<String, String>, cookies: Map<String, String>) {
            if (cookies.isEmpty()) return
            target.putAll(cookies)
        }

        fun buildAuthRoute(prefix: String, route: String): String {
            val cleanPrefix = prefix.trim().trim('/')
            val cleanRoute = route.trim().trimStart('/')
            return when {
                cleanPrefix.isBlank() -> "$siteUrl/$cleanRoute"
                cleanRoute.isBlank() -> "$siteUrl/$cleanPrefix"
                else -> "$siteUrl/$cleanPrefix/$cleanRoute"
            }
        }

        fun randomRequestId(length: Int = 6): String {
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            return buildString(length) {
                repeat(length) {
                    append(alphabet[Random.nextInt(alphabet.length)])
                }
            }
        }

        suspend fun fetchPageToken(
            authUrl: String,
            headers: Map<String, String>,
            cookieJar: Map<String, String>,
        ): String {
            fun String.looksLikeHtml(): Boolean {
                val trimmed = trimStart()
                return trimmed.startsWith("<!DOCTYPE", true) || trimmed.startsWith("<html", true)
            }

            suspend fun attempt(extraHeaders: Map<String, String> = emptyMap()): String {
                return app.get(
                    authUrl,
                    headers = headers + extraHeaders,
                    referer = "$siteUrl/",
                    cookies = cookieJar,
                ).text.trim()
            }

            fun parseToken(response: String): String? {
                if (response.isBlank() || response.looksLikeHtml()) return null
                return Regex(""""token"\s*:\s*"([^"]+)"""")
                    .find(response)
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.takeIf { it.isNotBlank() }
                    ?: response
                        .removeSurrounding("\"")
                        .takeIf { it.isNotBlank() && !it.startsWith("{") }
            }

            parseToken(attempt())?.let { return it }

            parseToken(attempt(
                mapOf(
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "text/plain,*/*",
                )
            ))?.let { return it }

            throw ErrorLoadingException("Missing page token")
        }

        val nativeResolved = try {
            val pageResponse = app.get(episodeUrl, referer = "$siteUrl/")
            val cookieJar = linkedMapOf<String, String>()
            mergeCookies(cookieJar, pageResponse.cookies)

            val document = runCatching { pageResponse.document }.getOrElse {
                Jsoup.parse(pageResponse.text, episodeUrl)
            }
            val csrfToken = document.selectFirst("meta[name=csrf-token]")?.attr("content")
                ?.takeIf { it.isNotBlank() }
                ?: throw ErrorLoadingException("Missing CSRF token")

            val keepAliveUrl = document.selectFirst("#keepAliveTokenRoute")?.attr("value")
                ?.ifBlank { null }
                ?: "$siteUrl/misc/token/keep-alive"
            val checkEpisodeUrl = document.selectFirst("#checkEp")?.attr("value")
                ?.ifBlank { null }
                ?: "${episodeUrl.trimEnd('/')}/check-episode"
            val routeScriptName = document.selectFirst("div.col-lg-12.mt-3[data-kk]")?.attr("data-kk")
                ?.ifBlank { null }
                ?: document.selectFirst("[data-kk]")?.attr("data-kk")
                ?.trim()
                ?.ifBlank { null }
            val availableServers = document.select("select#changeServer option[value]")
                .mapNotNull { option ->
                    val value = option.attr("value").trim().ifBlank { return@mapNotNull null }
                    val label = option.text()
                        .replace("\\s+".toRegex(), " ")
                        .trim()
                        .ifBlank { value }
                    ServerOption(value, label)
                }
                .distinctBy { it.value.lowercase() }
            val preferredServerNames = listOf(
                "kuramadrive",
                "linkbox",
                "streamhide",
                "nyomo",
                "sunrong",
            )
            fun serverPriority(server: ServerOption): Int {
                val normalizedName = "${server.value} ${server.label}"
                    .filter { it.isLetterOrDigit() }
                    .lowercase()
                return preferredServerNames.indexOfFirst { normalizedName.contains(it) }
                    .takeIf { it >= 0 }
                    ?: preferredServerNames.size
            }
            val serverOptions = availableServers
                .sortedBy(::serverPriority)
                .ifEmpty { listOf(ServerOption("kuramadrive", "Kuramadrive")) }

            val jsEnv = when {
                !routeScriptName.isNullOrBlank() -> {
                    app.get(
                        "$siteUrl/assets/js/$routeScriptName.js",
                        referer = episodeUrl,
                        cookies = cookieJar,
                    ).also { mergeCookies(cookieJar, it.cookies) }.text
                }
                else -> {
                    val arcSignalUrl = document.select("script[src]")
                        .firstOrNull { it.attr("src").contains("arc-signal", true) }
                        ?.attr("abs:src")
                        ?.ifBlank { null }
                        ?: throw ErrorLoadingException("Missing arc-signal JS")
                    val arcSignalText = app.get(
                        arcSignalUrl,
                        referer = episodeUrl,
                        cookies = cookieJar,
                    ).also { mergeCookies(cookieJar, it.cookies) }.text
                    val parsedScriptName = Regex("f=\"([A-Za-z0-9]+)\"")
                        .find(arcSignalText)
                        ?.groupValues
                        ?.getOrNull(1)
                        ?: throw ErrorLoadingException("Missing daily JS variable route")
                    app.get(
                        "$siteUrl/assets/js/$parsedScriptName.js",
                        referer = episodeUrl,
                        cookies = cookieJar,
                    ).also { mergeCookies(cookieJar, it.cookies) }.text
                }
            }

            val envMap = parseJsEnv(jsEnv)
            val prefixAuth = envMap["MIX_PREFIX_AUTH_ROUTE_PARAM"]
                ?: throw ErrorLoadingException("Missing auth prefix")
            val authRoute = envMap["MIX_AUTH_ROUTE_PARAM"]
                ?: throw ErrorLoadingException("Missing        ?: extractQuality("${source.id()} ${source.attr("label")} ${source.attr("title")} ${source.attr("res")}")
                emitLink(
                    url = videoUrl,
                    name = "$serverName ${quality ?: "Auto"}${if (quality != null) "p" else ""}",
                    quality = quality
                )
            }

            document.selectFirst("video#player[src], video[src], #player[src]")?.attr("abs:src")
                ?.takeIf { it.isNotBlank() }
                ?.let { videoUrl ->
                    emitLink(videoUrl)
                }

            document.select("[data-src], [data-url]").forEach { element ->
                listOf("data-src", "data-url").forEach { attr ->
                    val mediaUrl = element.attr("abs:$attr")
                        .ifBlank { fixUrlNull(element.attr(attr)).orEmpty() }
                    if (mediaUrl.contains(".m3u8", true) || mediaUrl.contains(".mp4", true)) {
                        val quality = extractQuality("${element.text()} ${element.className()} ${element.id()} $mediaUrl")
                        emitLink(
                            url = mediaUrl,
                            name = "$serverName ${quality ?: "Auto"}${if (quality != null) "p" else ""}",
                            quality = quality
                        )
                    } else if (isKnownEmbedUrl(mediaUrl)) {
                        extractEmbed(mediaUrl, serverName)
                    }
                }
            }

            document.select("a[href]").forEach { anchor ->
                val mediaUrl = anchor.attr("abs:href")
                    .ifBlank { fixUrlNull(anchor.attr("href")).orEmpty() }
                if (mediaUrl.contains(".m3u8", true) || mediaUrl.contains(".mp4", true)) {
                    val quality = extractQuality("${anchor.text()} ${anchor.className()} $mediaUrl")
                    emitLink(
                        url = mediaUrl,
                        name = "$serverName ${quality ?: "Direct"}${if (quality != null) "p" else ""}",
                        quality = quality
                    )
                } else if (isKnownEmbedUrl(mediaUrl) || mediaUrl.contains("dropbox", true)) {
                    extractEmbed(mediaUrl, serverName)
                }
            }
        }

        suspend fun extractFromText(body: String, serverName: String = "Kuramanime") {
            val normalized = body.replace("\\/", "/")
            Regex("""https?://[^"'\\s<]+(?:\.m3u8|\.mp4)[^"'\\s<]*""")
                .findAll(normalized)
                .map { it.value }
                .distinct()
                .forEach { mediaUrl ->
                    val quality = extractQuality(mediaUrl)
                    emitLink(
                        url = mediaUrl,
                        name = "$serverName ${quality ?: "Direct"}${if (quality != null) "p" else ""}",
                        quality = quality,
                        type = if (mediaUrl.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    )
                }
        }

        fun mergeCookies(target: MutableMap<String, String>, cookies: Map<String, String>) {
            if (cookies.isEmpty()) return
            target.putAll(cookies)
        }

        fun buildAuthRoute(prefix: String, route: String): String {
            val cleanPrefix = prefix.trim().trim('/')
            val cleanRoute = route.trim().trimStart('/')
            return when {
                cleanPrefix.isBlank() -> "$siteUrl/$cleanRoute"
                cleanRoute.isBlank() -> "$siteUrl/$cleanPrefix"
                else -> "$siteUrl/$cleanPrefix/$cleanRoute"
            }
        }

        fun randomRequestId(length: Int = 6): String {
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            return buildString(length) {
                repeat(length) {
                    append(alphabet[Random.nextInt(alphabet.length)])
                }
            }
        }

        suspend fun fetchPageToken(
            authUrl: String,
            headers: Map<String, String>,
            cookieJar: Map<String, String>,
        ): String {
            fun String.looksLikeHtml(): Boolean {
                val trimmed = trimStart()
                return trimmed.startsWith("<!DOCTYPE", true) || trimmed.startsWith("<html", true)
            }

            suspend fun attempt(extraHeaders: Map<String, String> = emptyMap()): String {
                return app.get(
                    authUrl,
                    headers = headers + extraHeaders,
                    referer = "$siteUrl/",
                    cookies = cookieJar,
                ).text.trim()
            }

            fun parseToken(response: String): String? {
                if (response.isBlank() || response.looksLikeHtml()) return null
                return Regex(""""token"\s*:\s*"([^"]+)"""")
                    .find(response)
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.takeIf { it.isNotBlank() }
                    ?: response
                        .removeSurrounding("\"")
                        .takeIf { it.isNotBlank() && !it.startsWith("{") }
            }

            parseToken(attempt())?.let { return it }

            parseToken(attempt(
                mapOf(
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "text/plain,*/*",
                )
            ))?.let { return it }

            throw ErrorLoadingException("Missing page token")
        }

        val nativeResolved = try {
            val pageResponse = app.get(episodeUrl, referer = "$siteUrl/")
            val cookieJar = linkedMapOf<String, String>()
            mergeCookies(cookieJar, pageResponse.cookies)

            val document = runCatching { pageResponse.document }.getOrElse {
                Jsoup.parse(pageResponse.text, episodeUrl)
            }
            val csrfToken = document.selectFirst("meta[name=csrf-token]")?.attr("content")
                ?.takeIf { it.isNotBlank() }
                ?: throw ErrorLoadingException("Missing CSRF token")

            val keepAliveUrl = document.selectFirst("#keepAliveTokenRoute")?.attr("value")
                ?.ifBlank { null }
                ?: "$siteUrl/misc/token/keep-alive"
            val checkEpisodeUrl = document.selectFirst("#checkEp")?.attr("value")
                ?.ifBlank { null }
                ?: "${episodeUrl.trimEnd('/')}/check-episode"
            val routeScriptName = document.selectFirst("div.col-lg-12.mt-3[data-kk]")?.attr("data-kk")
                ?.ifBlank { null }
                ?: document.selectFirst("[data-kk]")?.attr("data-kk")
                ?.trim()
                ?.ifBlank { null }
            val availableServers = document.select("select#changeServer option[value]")
                .mapNotNull { option ->
                    val value = option.attr("value").trim().ifBlank { return@mapNotNull null }
                    val label = option.text()
                        .replace("\\s+".toRegex(), " ")
                        .trim()
                        .ifBlank { value }
                    ServerOption(value, label)
                }
                .distinctBy { it.value.lowercase() }
            val preferredServerNames = listOf(
                "kuramadrive",
                "linkbox",
                "streamhide",
                "nyomo",
                "sunrong",
            )
            fun serverPriority(server: ServerOption): Int {
                val normalizedName = "${server.value} ${server.label}"
                    .filter { it.isLetterOrDigit() }
                    .lowercase()
                return preferredServerNames.indexOfFirst { normalizedName.contains(it) }
                    .takeIf { it >= 0 }
                    ?: preferredServerNames.size
            }
            val serverOptions = availableServers
                .sortedBy(::serverPriority)
                .ifEmpty { listOf(ServerOption("kuramadrive", "Kuramadrive")) }

            val jsEnv = when {
                !routeScriptName.isNullOrBlank() -> {
                    app.get(
                        "$siteUrl/assets/js/$routeScriptName.js",
                        referer = episodeUrl,
                        cookies = cookieJar,
                    ).also { mergeCookies(cookieJar, it.cookies) }.text
                }
                else -> {
                    val arcSignalUrl = document.select("script[src]")
                        .firstOrNull { it.attr("src").contains("arc-signal", true) }
                        ?.attr("abs:src")
                        ?.ifBlank { null }
                        ?: throw ErrorLoadingException("Missing arc-signal JS")
                    val arcSignalText = app.get(
                        arcSignalUrl,
                        referer = episodeUrl,
                        cookies = cookieJar,
                    ).also { mergeCookies(cookieJar, it.cookies) }.text
                    val parsedScriptName = Regex("f=\"([A-Za-z0-9]+)\"")
                        .find(arcSignalText)
                        ?.groupValues
                        ?.getOrNull(1)
                        ?: throw ErrorLoadingException("Missing daily JS variable route")
                    app.get(
                        "$siteUrl/assets/js/$parsedScriptName.js",
                        referer = episodeUrl,
                        cookies = cookieJar,
                    ).also { mergeCookies(cookieJar, it.cookies) }.text
                }
            }

            val envMap = parseJsEnv(jsEnv)
            val prefixAuth = envMap["MIX_PREFIX_AUTH_ROUTE_PARAM"]
                ?: throw ErrorLoadingException("Missing auth prefix")
            val authRoute = envMap["MIX_AUTH_ROUTE_PARAM"]
                ?: throw ErrorLoadingException("Missing auth route")
            val authKey = envMap["MIX_AUTH_KEY"rce.attr("label")} ${source.attr("title")} ${source.attr("res")}")
                emitLink(
                    url = videoUrl,
                    name = "$serverName ${quality ?: "Auto"}${if (quality != null) "p" else ""}",
                    quality = quality
                )
            }

            document.selectFirst("video#player[src], video[src], #player[src]")?.attr("abs:src")
                ?.takeIf { it.isNotBlank() }
                ?.let { videoUrl ->
                    emitLink(videoUrl)
                }

            document.select("[data-src], [data-url]").forEach { element ->
                listOf("data-src", "data-url").forEach { attr ->
                    val mediaUrl = element.attr("abs:$attr")
                        .ifBlank { fixUrlNull(element.attr(attr)).orEmpty() }
                    if (mediaUrl.contains(".m3u8", true) || mediaUrl.contains(".mp4", true)) {
                        val quality = extractQuality("${element.text()} ${element.className()} ${element.id()} $mediaUrl")
                        emitLink(
                            url = mediaUrl,
                            name = "$serverName ${quality ?: "Auto"}${if (quality != null) "p" else ""}",
                            quality = quality
                        )
                    } else if (isKnownEmbedUrl(mediaUrl)) {
                        extractEmbed(mediaUrl, serverName)
                    }
                }
            }

            document.select("a[href]").forEach { anchor ->
                val mediaUrl = anchor.attr("abs:href")
                    .ifBlank { fixUrlNull(anchor.attr("href")).orEmpty() }
                if (mediaUrl.contains(".m3u8", true) || mediaUrl.contains(".mp4", true)) {
                    val quality = extractQuality("${anchor.text()} ${anchor.className()} $mediaUrl")
                    emitLink(
                        url = mediaUrl,
                        name = "$serverName ${quality ?: "Direct"}${if (quality != null) "p" else ""}",
                        quality = quality
                    )
                } else if (isKnownEmbedUrl(mediaUrl) || mediaUrl.contains("dropbox", true)) {
                    extractEmbed(mediaUrl, serverName)
                }
            }
        }

        suspend fun extractFromText(body: String, serverName: String = "Kuramanime") {
            val normalized = body.replace("\\/", "/")
            Regex("""https?://[^"'\\s<]+(?:\.m3u8|\.mp4)[^"'\\s<]*""")
                .findAll(normalized)
                .map { it.value }
                .distinct()
                .forEach { mediaUrl ->
                    val quality = extractQuality(mediaUrl)
                    emitLink(
                        url = mediaUrl,
                        name = "$serverName ${quality ?: "Direct"}${if (quality != null) "p" else ""}",
                        quality = quality,
                        type = if (mediaUrl.contains(".m3u8", true)) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                    )
                }
        }

        fun mergeCookies(target: MutableMap<String, String>, cookies: Map<String, String>) {
            if (cookies.isEmpty()) return
            target.putAll(cookies)
        }

        fun buildAuthRoute(prefix: String, route: String): String {
            val cleanPrefix = prefix.trim().trim('/')
            val cleanRoute = route.trim().trimStart('/')
            return when {
                cleanPrefix.isBlank() -> "$siteUrl/$cleanRoute"
                cleanRoute.isBlank() -> "$siteUrl/$cleanPrefix"
                else -> "$siteUrl/$cleanPrefix/$cleanRoute"
            }
        }

        fun randomRequestId(length: Int = 6): String {
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            return buildString(length) {
                repeat(length) {
                    append(alphabet[Random.nextInt(alphabet.length)])
                }
            }
        }

        suspend fun fetchPageToken(
            authUrl: String,
            headers: Map<String, String>,
            cookieJar: Map<String, String>,
        ): String {
            fun String.looksLikeHtml(): Boolean {
                val trimmed = trimStart()
                return trimmed.startsWith("<!DOCTYPE", true) || trimmed.startsWith("<html", true)
            }

            suspend fun attempt(extraHeaders: Map<String, String> = emptyMap()): String {
                return app.get(
                    authUrl,
                    headers = headers + extraHeaders,
                    referer = "$siteUrl/",
                    cookies = cookieJar,
                ).text.trim()
            }

            fun parseToken(response: String): String? {
                if (response.isBlank() || response.looksLikeHtml()) return null
                return Regex(""""token"\s*:\s*"([^"]+)"""")
                    .find(response)
                    ?.groupValues
                    ?.getOrNull(1)
                    ?.takeIf { it.isNotBlank() }
                    ?: response
                        .removeSurrounding("\"")
                        .takeIf { it.isNotBlank() && !it.startsWith("{") }
            }

            parseToken(attempt())?.let { return it }

            parseToken(attempt(
                mapOf(
                    "X-Requested-With" to "XMLHttpRequest",
                    "Accept" to "text/plain,*/*",
                )
            ))?.let { return it }

            throw ErrorLoadingException("Missing page token")
        }

        val nativeResolved = try {
            val pageResponse = app.get(episodeUrl, referer = "$siteUrl/")
            val cookieJar = linkedMapOf<String, String>()
            mergeCookies(cookieJar, pageResponse.cookies)

            val document = runCatching { pageResponse.document }.getOrElse {
                Jsoup.parse(pageResponse.text, episodeUrl)
            }
            val csrfToken = document.selectFirst("meta[name=csrf-token]")?.attr("content")
                ?.takeIf { it.isNotBlank() }
                ?: throw ErrorLoadingException("Missing CSRF token")

            val keepAliveUrl = document.selectFirst("#keepAliveTokenRoute")?.attr("value")
                ?.ifBlank { null }
                ?: "$siteUrl/misc/token/keep-alive"
            val checkEpisodeUrl = document.selectFirst("#checkEp")?.attr("value")
                ?.ifBlank { null }
                ?: "${episodeUrl.trimEnd('/')}/check-episode"
            val routeScriptName = document.selectFirst("div.col-lg-12.mt-3[data-kk]")?.attr("data-kk")
                ?.ifBlank { null }
                ?: document.selectFirst("[data-kk]")?.attr("data-kk")
                ?.trim()
                ?.ifBlank { null }
            val availableServers = document.select("select#changeServer option[value]")
                .mapNotNull { option ->
                    val value = option.attr("value").trim().ifBlank { return@mapNotNull null }
                    val label = option.text()
                        .replace("\\s+".toRegex(), " ")
                        .trim()
                        .ifBlank { value }
                    ServerOption(value, label)
                }
                .distinctBy { it.value.lowercase() }
            val preferredServerNames = listOf(
                "kuramadrive",
                "linkbox",
                "streamhide",
                "nyomo",
                "sunrong",
            )
            fun serverPriority(server: ServerOption): Int {
                val normalizedName = "${server.value} ${server.label}"
                    .filter { it.isLetterOrDigit() }
                    .lowercase()
                return preferredServerNames.indexOfFirst { normalizedName.contains(it) }
                    .takeIf { it >= 0 }
                    ?: preferredServerNames.size
            }
            val serverOptions = availableServers
                .sortedBy(::serverPriority)
                .ifEmpty { listOf(ServerOption("kuramadrive", "Kuramadrive")) }

            val jsEnv = when {
                !routeScriptName.isNullOrBlank() -> {
                    app.get(
                        "$siteUrl/assets/js/$routeScriptName.js",
                        referer = episodeUrl,
                        cookies = cookieJar,
                    ).also { mergeCookies(cookieJar, it.cookies) }.text
                }
                else -> {
                    val arcSignalUrl = document.select("script[src]")
                        .firstOrNull { it.attr("src").contains("arc-signal", true) }
                        ?.attr("abs:src")
                        ?.ifBlank { null }
                        ?: throw ErrorLoadingException("Missing arc-signal JS")
                    val arcSignalText = app.get(
                        arcSignalUrl,
                        referer = episodeUrl,
                        cookies = cookieJar,
                    ).also { mergeCookies(cookieJar, it.cookies) }.text
                    val parsedScriptName = Regex("f=\"([A-Za-z0-9]+)\"")
                        .find(arcSignalText)
                        ?.groupValues
                        ?.getOrNull(1)
                        ?: throw ErrorLoadingException("Missing daily JS variable route")
                    app.get(
                        "$siteUrl/assets/js/$parsedScriptName.js",
                        referer = episodeUrl,
                        cookies = cookieJar,
                    ).also { mergeCookies(cookieJar, it.cookies) }.text
                }
            }

            val envMap = parseJsEnv(jsEnv)
            val prefixAuth = envMap["MIX_PREFIX_AUTH_ROUTE_PARAM"]
                ?: throw ErrorLoadingException("Missing auth prefix")
            val authRoute = envMap["MIX_AUTH_ROUTE_PARAM"]
                ?: throw ErrorLoadingException("Missing auth route")
            val authKey = envMap["MIX_AUTH_KEY"]
                ?: throw ErrorLoadingException("Missing auth key")
            val authToken = envMap["MIX_AUTH_TOKEN"]
                ?: throw ErrorLoadingException("Missing auth token")
            val pageTokenKey = envMap["MIX_PAGE_TOKEN_KEY"]
                ?: throw ErrorLoadingException("Missing page token key")
            val streamServerKey = envMap["MIX_STREAM_SERVER_KEY"]
                ?: throw ErrorLoadingException("Missing stream server key")

            runCatching {
                app.post(
                    keepAliveUrl,
                    data = emptyMap(),
                    referer = episodeUrl,
                    cookies = cookieJar,
                ).also { mergeCookies(cookieJar, it.cookies) }
            }

            val pageNumber = app.get(
                checkEpisodeUrl,
                referer = episodeUrl,
                cookies = cookieJar,
            ).also { mergeCookies(cookieJar, it.cookies) }
                .text
                .trim()
                .ifBlank { "1" }

            val pageTokenHeaders = mapOf(
                "X-CSRF-TOKEN" to csrfToken,
                "X-Fuck-ID" to "$authKey:$authToken",
                "X-Request-ID" to randomRequestId(),
                "X-Request-Index" to "0",
                "X-Requested-With" to "XMLHttpRequest",
            )
            val resolvedPage = Regex("""\d+""").find(pageNumber)?.value ?: "1"
            Log.e("Kuramanime", "Server: ${serverOptions.map { "${it.value}=${it.label}" }}")
            serverOptions.forEach { server ->
                val linksBeforeServer = emitted.size
                try {
                    val pageToken = fetchPageToken(
                        authUrl = buildAuthRoute(prefixAuth, authRoute),
                        headers = pageTokenHeaders + ("X-Request-ID" to randomRequestId()),
                        cookieJar = cookieJar,
                    )
                    val secureUrl = buildString {
                        append(episodeUrl)
                        append("?")
                        append(pageTokenKey)
                        append("=")
                        append(pageToken)
                        append("&")
                        append(streamServerKey)
                        append("=")
                        append(server.value)
                        append("&page=")
                        append(resolvedPage)
                    }

                    val secureResponse = app.post(
                        secureUrl,
                        data = mapOf("authorization" to LEVIATHAN_AUTHORIZATION),
                        headers = mapOf(
                            "Origin" to siteUrl,
                            "X-CSRF-TOKEN" to csrfToken,
                            "X-Requested-With" to "XMLHttpRequest",
                        ),
                        referer = episodeUrl,
                        cookies = cookieJar,
                    ).also { mergeCookies(cookieJar, it.cookies) }

                    val secureDocument = runCatching { secureResponse.document }.getOrElse {
                        Jsoup.parse(secureResponse.text, secureUrl)
                    }
                    extractEmbeds(secureDocument, server.label)
                    extractFromDocument(secureDocument, server.label)
                    extractFromText(secureResponse.text, server.label)
                    Log.e("Kuramanime", "${server.value}: total=${emitted.size}, panjang=${secureResponse.text.length}")
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Log.e("Kuramanime", "Stream server ${server.label} failed: ${error.message}")
                }
                Log.e("Kuramanime", "${server.value}: +${emitted.size - linksBeforeServer} links")
            }
            emitted.isNotEmpty()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Log.e("Kuramanime", "Native link extraction failed: ${error.message}")
            false
        }

        if (nativeResolved) {
            return true
        }

        val fallbackResponse = app.get(episodeUrl, referer = "$siteUrl/")
        val fallbackDocument = runCatching { fallbackResponse.document }.getOrElse {
            Jsoup.parse(fallbackResponse.text, episodeUrl)
        }
        extractEmbeds(fallbackDocument, "Kuramanime")
        extractFromDocument(fallbackDocument)
        extractFromText(fallbackResponse.text)
        if (emitted.isEmpty()) {
            Log.e("Kuramanime", "No playable links found for episode")
        }
        return emitted.isNotEmpty()
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val href = selectFirst("h5 a")?.attr("href")
            ?.let(::fixUrl)
            ?.let(::normalizeAnimeUrl)
            ?: return null
        val title = selectFirst("h5 a")?.text()?.trim()?.ifBlank { null } ?: return null
        val poster = selectFirst("div.product__item__pic")?.attr("data-setbg")?.let(::fixUrlNull)
        val typeLabel = select("div.product__item__text ul li").firstOrNull()?.text()?.trim()
        val badge = selectFirst("div.product__item__pic div.ep")?.text()?.replace("\\s+".toRegex(), " ")?.trim()
        val tvType = getType(typeLabel)

        return newAnimeSearchResponse(title, href, tvType) {
            posterUrl = poster
            if (badge?.contains("Ep", true) == true) {
                addSub(Regex("(\\d+)").find(badge)?.groupValues?.getOrNull(1)?.toIntOrNull())
            }
        }
    }

    private suspend fun extractEpisodes(seriesUrl: String, firstDocument: Document): List<Episode> {
        val episodeLinks = linkedMapOf<String, Pair<String, Int?>>()
        val pendingPages = ArrayDeque<String>()
        val visitedPages = linkedSetOf<String>()
        pendingPages.add(seriesUrl)

        fun addEpisodeAnchor(anchor: Element) {
            val href = fixUrl(anchor.attr("href"))
            val episode = Regex("Ep\\s*(\\d+)", RegexOption.IGNORE_CASE)
                .find(anchor.text())
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()
                ?: Regex("/episode/(\\d+)").find(href)?.groupValues?.getOrNull(1)?.toIntOrNull()
            if (!episodeLinks.containsKey(href)) {
                episodeLinks[href] = anchor.text().trim() to episode
            }
        }

        fun collectFromDocument(document: Document) {
            val popoverHtml = document.selectFirst("#episodeLists")?.attr("data-content").orEmpty()
            if (popoverHtml.isNotBlank()) {
                val popoverDoc = Jsoup.parseBodyFragment(popoverHtml)
                popoverDoc.select("a[href*=/episode/]").forEach(::addEpisodeAnchor)
                popoverDoc.select("a[href*='?page=']").forEach { anchor ->
                    val pageUrl = fixUrl(anchor.attr("href"))
                    if (!visitedPages.contains(pageUrl) && !pendingPages.contains(pageUrl)) {
                        pendingPages.add(pageUrl)
                    }
                }
            }

            document.select("a.ep-button[href*=/episode/]").forEach(::addEpisodeAnchor)
        }

        while (pendingPages.isNotEmpty() && visitedPages.size < 64) {
            val pageUrl = pendingPages.removeFirst()
            if (!visitedPages.add(pageUrl)) continue
            val document = if (pageUrl == seriesUrl) {
                firstDocument
            } else {
                app.get(pageUrl).document
            }
            collectFromDocument(document)
        }

        return episodeLinks.map { (href, info) ->
            val episodeNumber = info.second
            newEpisode(href) {
                name = info.first.ifBlank { "Episode ${episodeNumber ?: "?"}" }
                episode = episodeNumber
            }
        }.sortedBy { it.episode ?: Int.MAX_VALUE }
    }

    private fun normalizeAnimeUrl(url: String): String {
        val fixed = fixUrl(url)
        return fixed.substringBefore("/episode/").substringBefore("/batch/")
    }

    private fun parseJsEnv(jsBody: String): Map<String, String> {
        val objectStyle = Regex("""([A-Z_]+)\s*:\s*['"]([^'"]+)['"]""")
            .findAll(jsBody)
            .associate { it.groupValues[1] to it.groupValues[2] }

        if (objectStyle.isNotEmpty()) return objectStyle

        return Regex("""\b([A-Z_]+)\s*=\s*['"]([^'"]+)['"]""")
            .findAll(jsBody)
            .associate { it.groupValues[1] to it.groupValues[2] }
    }

    private fun getType(typeLabel: String?): TvType {
        return when {
            typeLabel.isNullOrBlank() -> TvType.Anime
            typeLabel.contains("movie", true) -> TvType.AnimeMovie
            typeLabel.contains("ova", true) || typeLabel.contains("special", true) -> TvType.OVA
            else -> TvType.Anime
        }
    }

    private companion object {
        const val LEVIATHAN_AUTHORIZATION = "kJuHHkaqcBFXiGMHQf6bJw8YAyDcwGD8Ur"
    }

    private data class ServerOption(
        val value: String,
        val label: String,
    )
}

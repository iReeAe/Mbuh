package com.kuramanime

import com.fasterxml.jackson.annotation.JsonProperty
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.fixUrl
import com.lagradost.cloudstream3.utils.parsedSafe
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.extractors.AesHelper
import com.lagradost.cloudstream3.extractors.DoodLaExtractor

object KuramanimeExtractors {
    suspend fun loadKnownExtractor(
        url: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        loadExtractor(url, referer, subtitleCallback, callback)
    }
}

class MyvidplayAz : DoodLaExtractor() {
    override var name = "MyVidPlay"
    override var mainUrl = "https://myvidplay.com"
}

class Kuramavip : ExtractorApi() {
    override val name = "Kuramavip"
    override val mainUrl = "https://kurama.rpmvip.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val baseUrl = Regex("""^https?://[^/]+""").find(url)?.value ?: mainUrl
        val hash = url.substringAfter("#", "")
            .ifBlank { url.substringAfterLast('/') }
            .substringAfterLast('/')
            .substringBefore('?')
            .substringBefore('&')
            .trim()
        if (hash.isBlank()) return

        val requestReferer = url.ifBlank { referer ?: "$mainUrl/" }
        val headers = mapOf(
            "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:134.0) Gecko/20100101 Firefox/134.0",
            "Origin" to baseUrl,
            "Referer" to requestReferer,
        )
        val encoded = app.get(
            "$baseUrl/api/v1/video?id=$hash",
            headers = headers,
            referer = requestReferer,
        ).text.trim()

        val decrypted = listOf("1234567890oiuytr", "0123456789abcdef")
            .firstNotNullOfOrNull { iv ->
                runCatching { AesHelper.decryptAES(encoded, "kiemtienmua911ca", iv) }.getOrNull()
            } ?: throw IllegalStateException("Failed to decrypt Kuramavip response")

        val source = Regex("\"source\"\\s*:\\s*\"(.*?)\"")
            .find(decrypted)
            ?.groupValues
            ?.getOrNull(1)
            ?.replace("\\/", "/")
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Kuramavip response did not contain a video source")

        val subtitleSection = Regex("\"subtitle\"\\s*:\\s*\\{(.*?)\\}", RegexOption.DOT_MATCHES_ALL)
            .find(decrypted)
            ?.groupValues
            ?.getOrNull(1)
        val subtitlePattern = Regex("\"([^\"]+)\"\\s*:\\s*\"([^\"]+)\"")
        subtitleSection?.let { section ->
            subtitlePattern.findAll(section).forEach { match ->
                val language = match.groupValues[1]
                val subtitleUrl = match.groupValues[2]
                    .substringBefore('#')
                    .replace("\\/", "/")
                if (subtitleUrl.isNotBlank()) {
                    subtitleCallback(newSubtitleFile(language, fixUrl(subtitleUrl)))
                }
            }
        }

        callback(
            newExtractorLink(
                source = name,
                name = name,
                url = fixUrl(source),
                type = ExtractorLinkType.M3U8,
            ) {
                this.referer = requestReferer
                this.quality = Qualities.Unknown.value
                this.headers = headers
            }
        )
    }
}

class Kuramadrive : ExtractorApi() {
    override val name = "DriveKurama"
    override val mainUrl = "https://kuramadrive.com"
    override val requiresReferer = true

    override suspend fun getUrl(
        url: String,
        referer: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        val page = app.get(url, referer = referer)
        val document = page.document
        val title = document.selectFirst("title")?.text().orEmpty()
        val csrfToken = document.selectFirst("meta[name=csrf-token]")?.attr("content")
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Kuramadrive page is missing its CSRF token")
        val route = document.selectFirst("input#routeCheckAvl")?.attr("value")
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Kuramadrive page is missing its playback route")

        val sourceUrl = app.get(
            fixUrl(route),
            headers = mapOf(
                "X-Requested-With" to "XMLHttpRequest",
                "X-CSRF-TOKEN" to csrfToken,
            ),
            referer = url,
            cookies = page.cookies,
        ).parsedSafe<Source>()?.url
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Kuramadrive did not return a video URL")

        val quality = Regex("""(\d{3,4})[pP]""")
            .find(title)
            ?.groupValues
            ?.getOrNull(1)
            ?.toIntOrNull()
            ?: Qualities.Unknown.value
        val playbackReferer = "$mainUrl/"

        callback(
            newExtractorLink(
                source = name,
                name = if (quality == Qualities.Unknown.value) name else "$name ${quality}p",
                url = fixUrl(sourceUrl),
                type = if (sourceUrl.contains(".m3u8", true)) {
                    ExtractorLinkType.M3U8
                } else {
                    ExtractorLinkType.VIDEO
                },
            ) {
                this.referer = playbackReferer
                this.quality = quality
                this.headers = mapOf(
                    "Referer" to playbackReferer,
                    "Origin" to mainUrl,
                )
            }
        )
    }

    private data class Source(
        @JsonProperty("url") val url: String? = null,
    )
}

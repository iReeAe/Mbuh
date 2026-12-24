package com.kuramanime

import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorApi
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.fixUrl
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.extractors.AesHelper
import com.lagradost.cloudstream3.extractors.DoodLaExtractor
import com.lagradost.cloudstream3.extractors.VidStack

object KuramanimeExtractors {
    suspend fun loadKnownExtractor(
        url: String,
        serverName: String,
        referer: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ) {
        loadExtractor(url, referer, subtitleCallback) { link ->
            val finalName = if (link.name.equals(serverName, true)) {
                link.name
            } else {
                "$serverName - ${link.name}"
            }

            callback(
                newExtractorLink(
                    source = link.source,
                    name = finalName,
                    url = link.url,
                    type = link.type,
                ) {
                    this.referer = link.referer.takeIf { it.isNotBlank() } ?: referer
                    this.quality = link.quality
                    this.headers = link.headers
                    this.extractorData = link.extractorData
                }
            )
        }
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

        val requestReferer = referer?.takeIf { it.isNotBlank() } ?: url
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

        val source = Regex(""""source"\s*:\s*"(.*?)"""")
            .find(decrypted)
            ?.groupValues
            ?.getOrNull(1)
            ?.replace("\\/", "/")
            ?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Kuramavip response did not contain a video source")

        val subtitleSection = Regex(""""subtitle"\s*:\s*\{(.*?)\}""", RegexOption.DOT_MATCHES_ALL)
            .find(decrypted)
            ?.groupValues
            ?.getOrNull(1)
        val subtitlePattern = Regex(""""([^"\]+)"\s*:\s*"([^"]+)"""")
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
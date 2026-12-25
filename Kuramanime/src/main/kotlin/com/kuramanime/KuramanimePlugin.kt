package com.kuramanime

import android.content.Context
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin

@CloudstreamPlugin
class KuramanimePlugin : Plugin() {
    override fun load(context: Context) {
        registerExtractorAPI(Kuramavip())
        registerExtractorAPI(Kuramadrive())
        registerExtractorAPI(KuramaLinkbox())
        registerExtractorAPI(Streamhide())
        registerExtractorAPI(Nyomo())
        registerExtractorAPI(Sunrong())
        registerExtractorAPI(MyvidplayAz())
        registerExtractorAPI(KuramaByse())
        registerExtractorAPI(KuramaPlaymogo())
        registerMainAPI(Kuramanime())
    }
}

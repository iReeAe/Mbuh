
package com.kn

import com.lagradost.cloudstream3.plugins.BasePlugin

class KNPlugin : BasePlugin() {
    override fun load() {
        registerMainAPI(KNProvider())
    }
}

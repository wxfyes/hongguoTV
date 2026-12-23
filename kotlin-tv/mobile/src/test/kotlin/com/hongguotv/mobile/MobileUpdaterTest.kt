// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileUpdaterTest {
    @Test
    fun compareVersionsHandlesSemanticTags() {
        assertTrue(MobileUpdater.compareVersions("1.0.1", "1.0.0") > 0)
        assertTrue(MobileUpdater.compareVersions("1.2.0", "1.10.0") < 0)
        assertEquals(0, MobileUpdater.compareVersions("1.0.0-debug", "1.0.0"))
    }

    @Test
    fun prioritizesChinaMirrorsAndParsesManifest() {
        val origin = "https://github.com/wxfyes/hongguoTV/releases/download/mobile-v1.2.0/a.apk"
        val urls = MobileUpdater.acceleratedUrls(origin)
        assertEquals("https://gh-proxy.org/$origin", urls.first())
        assertEquals(origin, urls.last())

        val info = MobileUpdater.parseManifestJson(
            """{"version":"1.2.1","tag":"mobile-v1.2.1","apkName":"hongguo-mobile-1.2.1-universal.apk","apkUrl":"$origin","sizeBytes":18500000,"notes":"ok"}""",
        )
        assertNotNull(info)
        assertEquals("1.2.1", info?.version)
        assertEquals("mobile-v1.2.1", info?.tag)
    }
}

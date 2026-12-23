// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopUpdaterTest {
    @Test
    fun compareVersionsOrdersSemanticVersionsCorrectly() {
        assertTrue(DesktopUpdater.compareVersions("1.0.1", "1.0.0") > 0)
        assertTrue(DesktopUpdater.compareVersions("1.2.0", "1.10.0") < 0)
        assertEquals(0, DesktopUpdater.compareVersions("1.0.0", "1.0.0"))
        assertNull(DesktopUpdater.parseVersion("1.0.0-beta"))
    }

    @Test
    fun prioritizesChinaMirrorsAndPicksOsAssetFromManifest() {
        val msiUrl = "https://github.com/wxfyes/hongguoTV/releases/download/desktop-v1.2.1/HongguoTV-Desktop-1.2.1-windows-x64.msi"
        val manifest = """
            {
              "version": "1.2.1",
              "tag": "desktop-v1.2.1",
              "assets": [
                {"name": "HongguoTV-Desktop-1.2.1-windows-x64.msi", "url": "$msiUrl"},
                {"name": "HongguoTV-Desktop-1.2.1-linux-amd64.deb", "url": "https://github.com/wxfyes/hongguoTV/releases/download/desktop-v1.2.1/a.deb"}
              ],
              "notes": "mirror ok"
            }
        """.trimIndent()
        val win = DesktopUpdater.parseManifestJson(manifest, osName = "Windows 11", osArch = "amd64")
        assertNotNull(win)
        assertEquals(msiUrl, win?.assetUrl)
        assertEquals("https://gh-proxy.org/$msiUrl", win?.acceleratedAssetUrl)
    }
}

// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import org.junit.Assert.assertEquals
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
}

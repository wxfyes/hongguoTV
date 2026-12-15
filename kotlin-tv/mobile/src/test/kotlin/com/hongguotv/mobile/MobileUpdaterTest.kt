// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MobileUpdaterTest {
    @Test
    fun compareVersionsHandlesSemanticTags() {
        assertTrue(MobileUpdater.compareVersions("1.0.1", "1.0.0") > 0)
        assertTrue(MobileUpdater.compareVersions("1.2.0", "1.10.0") < 0)
        assertEquals(0, MobileUpdater.compareVersions("1.0.0-debug", "1.0.0"))
    }
}

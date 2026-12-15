// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalVideoServerTest {
    @Test
    fun parseRangeHandlesFullOpenEndedBoundedAndSuffixRanges() {
        val full = LocalVideoServer.parseRange(null, 1000L)!!
        assertEquals(0L, full.start)
        assertEquals(999L, full.end)
        assertFalse(full.partial)

        val open = LocalVideoServer.parseRange("bytes=100-", 1000L)!!
        assertEquals(100L, open.start)
        assertEquals(999L, open.end)
        assertTrue(open.partial)

        val bounded = LocalVideoServer.parseRange("bytes=100-199", 1000L)!!
        assertEquals(100L, bounded.start)
        assertEquals(199L, bounded.end)
        assertTrue(bounded.partial)

        val clamped = LocalVideoServer.parseRange("bytes=900-5000", 1000L)!!
        assertEquals(900L, clamped.start)
        assertEquals(999L, clamped.end)

        val suffix = LocalVideoServer.parseRange("bytes=-200", 1000L)!!
        assertEquals(800L, suffix.start)
        assertEquals(999L, suffix.end)
        assertTrue(suffix.partial)
    }

    @Test
    fun parseRangeRejectsInvalidRanges() {
        assertNull(LocalVideoServer.parseRange("bytes=1000-", 1000L))
        assertNull(LocalVideoServer.parseRange("bytes=500-400", 1000L))
        assertNull(LocalVideoServer.parseRange("items=0-10", 1000L))
        assertNull(LocalVideoServer.parseRange("bytes=-0", 1000L))
    }
}

// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Test

class CoverUrlNormalizationTest {
    @Test
    fun `rewrites p3 and p6 fqnovelpic heic covers to byteimg jpeg keeping query`() {
        val p3 =
            "https://p3-reading-sign.fqnovelpic.com/novel-pic/f55cf2b631669c608f00639420def04c~tplv-81nmtwyey9-superreso-aifit:400:0.heic?lk3s=64477e16&x-expires=1800000&x-signature=abc%3D"
        assertEquals(
            "https://p3-novel.byteimg.com/novel-pic/f55cf2b631669c608f00639420def04c~tplv-81nmtwyey9-superreso-aifit:400:0.jpeg?lk3s=64477e16&x-expires=1800000&x-signature=abc%3D",
            normalizeCoverUrl(p3),
        )

        val p6 =
            "https://p6-reading-sign.fqnovelpic.com/novel-pic/abc~tplv-resize:300:0.HEIC?x-signature=xyz"
        assertEquals(
            "https://p6-novel.byteimg.com/novel-pic/abc~tplv-resize:300:0.jpeg?x-signature=xyz",
            normalizeCoverUrl(p6),
        )
    }

    @Test
    fun `keeps non-heic or other hosts untouched`() {
        val jpeg = "https://p3-novel.byteimg.com/novel-pic/abc~tplv-resize:300:0.jpeg?x=1"
        assertEquals(jpeg, normalizeCoverUrl(jpeg))

        val p9 = "https://p9-reading-sign.fqnovelpic.com/novel-pic/abc~tplv-resize:300:0.heic?x=1"
        assertEquals(p9, normalizeCoverUrl(p9))

        val video = "https://v26-default.365yg.com/video/12345.mp4"
        assertEquals(video, normalizeCoverUrl(video))
    }
}

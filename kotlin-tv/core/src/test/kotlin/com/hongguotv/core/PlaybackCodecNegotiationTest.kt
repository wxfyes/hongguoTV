package com.hongguotv.core

import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class PlaybackCodecNegotiationTest {
    private val model = JSONObject().put("fallback_api", JSONObject()
        .put("fallback_api", "https://vas.example.org/video/fplay?codec_type=4"))
    private val primary = Rendition(1080, "h265", 1080, 1920, "https://cdn.example.org/primary", null)

    private fun transport(requests: MutableList<String>, lowerAvc: Boolean) =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val type = request.url.queryParameter("codec_type")!!
            requests += type
            val low = lowerAvc && type == "3"
            val codec = if (low) "h264" else "h265"
            val width = if (low) 720 else 1080
            val height = if (low) 1280 else 1920
            val payload = """{"video_info":{"data":{"video_list":{"video_1":{"codec_type":"$codec","vwidth":$width,"vheight":$height,"main_url":"https://cdn.example.org/$type"}}}}}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(payload.toResponseBody()).build()
        }.build()

    @Test fun highHevcOnlyPrimaryNegotiatesALowerCompatibleRendition() {
        val requests = mutableListOf<String>()
        val acceptable: (Rendition) -> Boolean = { it.quality <= 720 && it.codec == "h264" }
        val ladder = MobilePlayback.compatibleLadder(model, transport(requests, true), listOf(primary), acceptable)
        assertEquals(listOf("1", "3"), requests)
        assertEquals(listOf(720), ladder.playbackOrder(720, acceptable).map { it.quality })
        assertEquals("h264", ladder.playbackOrder(720, acceptable).single().codec)
    }

    @Test fun unavailableLowerQualityStopsAfterTwoNegotiationsWithoutExceedingLimit() {
        val requests = mutableListOf<String>()
        val ladder = MobilePlayback.compatibleLadder(model, transport(requests, false), listOf(primary)) { it.quality <= 720 }
        assertEquals(listOf("1", "3"), requests)
        assertTrue(ladder.playbackOrder(720).isEmpty())
    }

    @Test fun playablePrimaryAndMissingFallbackDoNotAddNetworkRequests() {
        val requests = mutableListOf<String>()
        val transport = transport(requests, true)
        assertEquals(listOf(primary), MobilePlayback.compatibleLadder(model, transport, listOf(primary)).renditions)
        assertEquals(listOf(primary), MobilePlayback.compatibleLadder(JSONObject(), transport, listOf(primary)) { false }.renditions)
        assertTrue(requests.isEmpty())
    }

    @Test fun dashOnlyModelNegotiatesMuxedMp4WithoutForceFids() {
        val dashModel = JSONObject()
            .put("dynamic_video", JSONObject().put("dynamic_type", "segment_base"))
            .put(
                "fallback_api",
                "https://vas.example.org/video/fplay?codec_type=3&format_type=dash&force_fids=YWZmMg==",
            )
        val seen = mutableListOf<String>()
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            val url = chain.request().url
            seen += "${url.queryParameter("format_type")}:${url.queryParameter("codec_type")}:${url.queryParameter("force_fids")}"
            val codec = if (url.queryParameter("codec_type") == "0") "h264" else "h265"
            val payload = """{"video_info":{"data":{"video_list":{"video_1":{"codec_type":"$codec","vwidth":754,"vheight":388,"main_url":"https://cdn.example.org/$codec.mp4"}}}}}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(payload.toResponseBody()).build()
        }.build()

        val hevcLadder = MobilePlayback.compatibleLadder(dashModel, transport, emptyList()) { it.codec == "h265" }
        assertEquals(listOf("mp4:1:null"), seen)
        assertEquals("h265", hevcLadder.renditions.single().codec)

        seen.clear()
        val avcLadder = MobilePlayback.compatibleLadder(dashModel, transport, emptyList()) { it.codec == "h264" }
        assertEquals(listOf("mp4:1:null", "mp4:0:null"), seen)
        assertEquals(listOf("h265", "h264"), avcLadder.renditions.map { it.codec })
    }

    @Test fun dashOnlyModelPreservesForceFidsWhenSignedInAuthQuery() {
        // Base64("stream_type,force_fids") == "c3RyZWFtX3R5cGUsZm9yY2VfZmlkcw=="
        val dashModel = JSONObject().put(
            "fallback_api",
            "https://vas.example.org/video/fplay?codec_type=3&format_type=dash&force_fids=abc&auth_query=c3RyZWFtX3R5cGUsZm9yY2VfZmlkcw==",
        )
        var capturedFids: String? = null
        val transport = OkHttpClient.Builder().addInterceptor { chain ->
            capturedFids = chain.request().url.queryParameter("force_fids")
            val payload = """{"video_info":{"data":{"video_list":{"video_1":{"codec_type":"h265","vwidth":754,"vheight":388,"main_url":"https://cdn.example.org/h265.mp4"}}}}}"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(payload.toResponseBody()).build()
        }.build()

        val ladder = MobilePlayback.compatibleLadder(dashModel, transport, emptyList())
        assertEquals("abc", capturedFids)
        assertEquals(1, ladder.renditions.size)
    }
}

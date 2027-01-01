// SPDX-License-Identifier: GPL-3.0-only
import XCTest
@testable import HongguoIOS

/// Byte-for-byte golden vector parity tests against Kotlin `:core`.
final class ProtocolGoldenTests: XCTestCase {

    func testSM3MatchesBouncyCastle() {
        XCTAssertEqual(
            ByteUtils.hexString(ByteUtils.sm3([])),
            "1ab21d8355cfa17f8e61194831e81a8f22bec8c728fefb747ed035eb5082aa2b"
        )
        XCTAssertEqual(
            ByteUtils.hexString(ByteUtils.sm3(Array("hongguo-test-2027".utf8))),
            "fa77088cd1d3d54da35cb47c91e821b037dae9d47a7bd02dc1519e4ccc4250a2"
        )
        XCTAssertEqual(
            ByteUtils.hexString(ByteUtils.sm3([UInt8](repeating: 0, count: 16))),
            "106e34a2b8c7bb13156cfdd0d91379dcc47543dcf9787c68ae5eb582620ae6e8"
        )
    }

    func testAesV3V4AndV5MatchKotlin() {
        let src248: [UInt8] = (0..<248).map { UInt8(($0 * 37 + 13) & 255) }
        let key16 = ByteUtils.hex("f1593376766ea98d34f31b057a9d5be4")
        let iv16 = ByteUtils.hex("1fe109a4125283f418de9e051a969e12")

        let v4 = ByteUtils.hexString(AesV3(key: key16, timestamp: 1735689600, v5: false).encrypt(src248, iv: iv16))
        XCTAssertEqual(
            v4,
            "642d32577ca9c4ea90355a7ba4c9ee12385d82a7dcf9143b60a5aacbf4193c63888dd2f71c41668ab0f5fa1f44618cb258dd62437c91b6db80050a6f84b1dc03a86d7293ace9042b50559abfe4092e52789d82e31c31547b20e5aa0b34597ca248cd12375c81a6ca70357a5b84a9cef3181d6283acd9f41ac0658aabc4f11c43e88df2d3ec29446a10b5dafb24416e9338fd02235c7994ba60256a4f7491bee2880d52738cc9e40b30553a9fc4e90c33d87de2c7ec11345a80858aef04395c83a8cdb2132c6184aa50d51a3b7481acd3783d02678cb1d4fa20456a8fa4d9fe23486d92b3cc01264bf0b5fadf04214e7398bda2073c51769ac0"
        )

        let v5 = ByteUtils.hexString(AesV3(key: key16, timestamp: 1735689601, v5: true).encrypt(src248, iv: iv16))
        XCTAssertEqual(
            v5,
            "f84d32576ca546eb11757a7fa4cdee13391da2a7dcf5963b60c5aac7e419be6188add2f70c41e68bb1d5fa1f44698eb1d8bd024f7c95b6d901654a6794bdde01284d729fbce1062b5135babff40dae5179dde2ef0c31d67ba085ea0f345dfea3c9ad123f5c8126cbf1553a5794ad4ef3187d628fbcd5f61b41258aa7d4fd1e4369cd92d7ec21466b90b5faf7344dee91b99d022f5c7596b9e1452a477499bee3096d727f8cc1e60b31555a9fd4ed8e33583da2c7fc11365b80a5cae7143d5e81a9cdd21f2c6106a9d1b53a376489aed3f95d626f8cb5d6f920456a87a4d9fe21486db2bfdc01a64970d59adf042d4e7198fdc20f2c55f699c0"
        )
    }

    func testArgusLadonGorgon8404MatchKotlin() {
        let q = "aid=8662&device_id=1905892595378490&version_name=7.4.7.32&ts=1735689600"
        let stub = ByteUtils.hexString(ByteUtils.md5(Array("body123".utf8)))
        let argus = ArgusSigner.sign(
            query: q, stubHex: stub, ts: 1735689600, aid: 8662,
            licenseId: 1611921764, deviceId: "1905892595378490",
            installId: "1905892595382586", randField: 0x12345678
        )
        XCTAssertEqual(
            argus,
            "8oHAH26Sbp9WBxIQWA8MN9eox+aFcBalk7RNICCaGHil3WSCsvwzNPkjLnwDkbX9mYJC8CpI2sbJuMgZTYqVPw8UtZyDQOvATvbJNOGYv6a6ic4UPxVnGmw8Wxh+HiOLeMSg1J6+b/KHHVG0DnugjpozGGNI90NDlhnPMi0ASJmGCr9CRmAdS+OnuUZ5gmK38DlSRZrvveZSPjfZt4yx9FkAgfEJGmbx5HfDvAabdPYHTCjADhztSq4FvZEKrwl4OuVtynAeTUAX7cDN95EvllqwR+VFLitvTAFniaWjYAkB3A=="
        )

        let ladon = LadonSigner.encrypt(khronos: 1735689600, lcId: 1611921764, aid: 8662, randomBytes: ByteUtils.hex("11223344"))
        XCTAssertEqual(ladon, "ESIzRHefy2H7hYCU8khWs7QKkmNiOFD9GEufakOjqE0b/iD0")

        let gorgon = Gorgon8404.generate(param: q, ts: 1735689600, rand1: 0x2a, rand2: 0x7f)
        XCTAssertEqual(gorgon, "84042a7f0000fce669bf38d23c5d9671a1f48935617c")
    }

    func testPlayerAndCommentSignaturesMatchKotlin() {
        let q = "aid=8662&device_id=1905892595378490&version_name=7.4.7.32&ts=1735689600"
        let nonce11 = ByteUtils.hex("0102030405060708090a0b")
        let sig = PlayerSignatureV2()

        let ps = sig.headers(query: q, body: Array("body123".utf8), deviceId: "1905892595378490", now: 1735689600000, nonce: nonce11)
        XCTAssertEqual(ps["X-Gorgon"], "8404401c0000f0d715aced86e4327022103fad22c99990f79deb")
        XCTAssertEqual(ps["X-Ladon"], "AwQFBgxgKZfgXejHc7UIjRdEOxZhGBJewU7P4YM5/HQTETVT")
        XCTAssertEqual(ps["X-SS-STUB"], "24C6C90FEC1545AD74C2AEDBABF484DE")
        XCTAssertEqual(
            ps["X-Argus"],
            "PMxgwBGTyTyTyVyMS+7eO8hBy5PXoolAytHgfVVPain2x9rgLXbTqnriP/5EAx7ujoENJuPliBVKG6mnoDiRELL1xcPigTMEGSPHvVnfzjdPVK+LWp152Cyo5MxaYZCdml1+1+376/sFDFSNiUOO6kz2IpwxKM4/TEkUrNvq9pcnzuukbCOweicbnV7HHqZJcCu9F0EtsFVaVt3XKHF/F37wl8PuU8VTCRUy0ppPUmqxbYQxfw6v2jnyYjpDtxhR+y0z1wD2LUAY1dARbqfjrRwRnK/4H+oyHtaWb+qfRUPvLQ=="
        )

        let cs = sig.commentHeaders(query: q, now: 1735689600000, nonce: nonce11)
        XCTAssertEqual(cs["X-Gorgon"], "840440e200002df7a37bff447dece3898d8546b77f24f4a3f9fa")
        XCTAssertEqual(cs["X-Ladon"], "AwQFBgxgKZfgXejHc7UIjRdEOxZnfrwAzFAlv0Cqi9J16ndL")
        XCTAssertEqual(
            cs["X-Argus"],
            "PMxPj+JImxTKEfQuAsVmWpqW1DRrSzhatpI88uHwUocRcGAB34BYoxTXN4ro/TrQ/Wi+rMnPX0y2Au78Nx2vd8nJtgGbld1nbUqzcMwu3mei1khTpo6IOBFk8j00wCKI5RvfcCeZjQ1h1HLwP8EZdvEcspJBvgEl/xknLXEWptK4u8L0GXXBmjcQNPKRH+ZboSJ4dbYN/8gH2Jw4iM3J8oma"
        )
    }

    func testSignerV4AndV5MatchKotlin() {
        let s4 = HongguoSigner(
            clock: { 1735689600000 },
            device: VendorConstants.deviceOrdered,
            random: { 0.25 },
            processNonce: "ATESTNONCE0123456789ABCD",
            mobileV5: false
        )
        let req4 = s4.sign(
            base: "https://api5-normal-sinfonlineb.fqnovel.com/test",
            values: [("a", "1"), ("b", "hello world")],
            body: Array("{}".utf8)
        )
        XCTAssertEqual(req4.url, "https://api5-normal-sinfonlineb.fqnovel.com/test?a=1&b=hello%20world&ts=1735689600&_rticket=1735689600004")
        XCTAssertEqual(req4.headers["x-gorgon"], "8404004040019bd673047d75164a6235404121f54889c3d6abf4")
        XCTAssertEqual(req4.headers["x-helios"], "AAAAQPDO5/6bBnJkY39KNVCg2VHlYrNwGsGtI+hn8Ro1cDwL")
        XCTAssertEqual(
            req4.headers["x-medusa"],
            "g4V0Z3dtK51XUqhcVq+8F9dKFX8AAAABARVAABBIAWOCOHwmR+UB4gW8BKjJLRBzRufnoCSY42WXp7Mz7N0CCkUBj6BwviybT0x4qkdOpt3cLTaGYFyK1SfEJVsUMafGlw6DBMjEd0BxX2PTa5O7c6VbdoXCKnQDKtaR4W4lHSnW6DY+GR+ARb8WNyvhwQb8XFJJNqS2pK52+KEesT/BSYwU4TRF4Qiu7GXnsiv/IBWROECRvqbhyYkweUWseJ3SbFG12YAW4MEty7lp/5mhIDaQJRdfP8RDSeUMlX5gv3thecoMzw1sLD3eYqcr9fW/BAkaebt+xY98M7mAHteZkeev+ZJfWovUcAHvzGdMpb1Ac1BwcYxBjvoK3Qg/QC8vyP2IgWKRoNf5istlXetJehRutXDVsR6c9qlbEBDOA+/pL+uRCdgPQcHBjAg/pDTv35oSg1w0HgVpJevvSGrJ1fBF/V8YIVqfS326TAhzKCf2UzzIxkDijplR49igfZ4rxVvm+7Z6PKI+1xU7L6eDivkBIAE/ovnNcZhuV9gm0PB50EwPPvOhz0vc2DdjLvu4rhvSwKXaBX+7L+uEKISFBnQB+0o25RAAVxpOu91Q3Ot8RVETIn9oJH5Hz+1fGYBXvbfdCG+yxf3//EGH/AfnXJzAvUTmnB0uIctmmdkQbClaFUHGHsnvernT3mdrThlou+Rc/4DkvSa0X78Ty3KhQ5c0er4L4wHI21AGPogagOIj/t0nGUkmbxPHRWQKEfe0wx+fPbC8LZ8mB6rIGmZ5Kw/ClUdFQROKQswKt0puWIc7IJJgbP7NwH3d/TQWNCbzGDjw8PT3/640d9UpNrZda7rGrr99+g4yscfFCdepNCMhL/b8hECSrPg3CiaxHFLhHkksAA4a9rHIx6ZsyspgTMN5hsfPN4L4SwazVP9eHlewxt5JQ71KB8mTD1o5wg8KVLgc2YnvUDMJGMnWjUWZOxh9Zl9wj7xYo64Z//+/////vr8AQA=="
        )

        let s5 = HongguoSigner(
            clock: { 1735689600000 },
            device: VendorConstants.deviceOrdered,
            random: { 0.25 },
            processNonce: "ATESTNONCE0123456789ABCD",
            mobileV5: true
        )
        let req5 = s5.signPlayback(
            base: "https://reading.snssdk.com/novel/player/video_model/v1/",
            values: VendorConstants.mergeOrdered(VendorConstants.deviceOrdered, [("cdid", "test-cdid-1234")]),
            body: Array("{\"video_id\":\"123\"}".utf8),
            now: 1735689600000
        )
        XCTAssertEqual(req5.headers["x-khronos"], "1735689600")
        XCTAssertEqual(req5.headers["x-helios"], "AAAAQLA+AtJCR16yHZ+TXDxCLKpwvGRogoLqTfhaFwfjAgm/")
        XCTAssertEqual(
            req5.headers["x-medusa"],
            "hYV0Z63OO63J8HkkvzDaS6LouDEAAAAByMoAAABEgSQIWOyO8EeHpfB3t2UpErXuB37EIt4LHoee+3ntiSUdok9D4PODS9DWOnoIkqQcZx5CQsjC64cuJauaiCARqswlP2mXwFvrn3WtQGmSUDMFDPACZ9sWiZs+oiQZx0IkQ11cf2K2ygKl8mmJs9Wi5DXkQcZf+xvJcKtkEqSkdcH59yR9LescmExRMEjt2fMJS3Gipsw2qW0K067g0AtaLD0UHTcopfZXjMCQt9zvnBWBuUFLebQTOXRRXtwqsY5QM3+s1vo9hc/jmdWkrqu+oS6FcNZFfSnoWw8RRv0Dwq5lpIYUvtZTwYnXlfnax/uv9+3pyBpi9CWgZvOFRVpkB5eE4dLAQytMuNa2O0wWpDHyx24qz+RJDAauEZezHxAHAYqTRyRfabocH7eXzUP0BUOYgxJeWrbsx6WJ0DwJi0YuHeMfyA+ITX1vHLgnqMRnyiDmj/tjR+kYwlezyZBS7l6xof/wzzl5DByWmMtOCU9Xg6SfTn2UeHRQF93sOMhYxIAdlHgm8LuxP1zMtED/0eYLv/gOwUI6mx/Yp05oMJf4oTmxys6JyDLM7mK+XqFy9gSrHZD4Vo6d9gKvVkDBcvdZwRLicNxCEbasMvD43qJsBaT1jgDyvixzl5FGdUldVT99cF11bu3XqHyahdbzph5hPnFepJ0YDODVN51uk7JXt1+Xw4erxcx0NL7IeKsua1ocHTVi5jo4NFI9Ro6OQX+olRxPqamSiSLDxP2LStUFgHXdbpAWaAVAgsV0LU3+qwqnw9NNBezteJR6iIq0LjZGQEhY7P/qp1wfIwjnMq+kQwSHfbT37InkveMZCWQLb0nEtmIsEUXq9KcThCAsoPriAjvQN/F1NBoJv////7////8AQA=="
        )
    }

    func testMediaCryptoAndWebLoginMixMatchKotlin() throws {
        let key = try MediaCrypto.deriveKey("/8MThFrNEYFfzBCcaeUSmWzlK61h5y2qYuQytUjPNLJLzg==")
        XCTAssertEqual(ByteUtils.hexString(key), "0123456789abcdef0123456789abcdef")

        XCTAssertEqual(WebLoginClient.mix("+86 13800138000"), "2e3d332534363d353534363d353535")
    }

    func testVodSkipPolicyAndM3u8AdStrip() {
        let skip = VodSkipConfig(introMs: 90_000, outroMs: 120_000)
        // Normal episode should auto-skip intro
        XCTAssertEqual(
            VodSkipPolicy.introSeekTargetMs(skip: skip, episodeCount: 24, durationMs: 2_700_000, currentPosMs: 1_000, pendingResumeMs: 0),
            90_000
        )
        // Single movie must not skip
        XCTAssertNil(
            VodSkipPolicy.introSeekTargetMs(skip: skip, episodeCount: 1, durationMs: 5_400_000, currentPosMs: 1_000, pendingResumeMs: 0)
        )
        // Outro triggers on non-final episode
        XCTAssertTrue(
            VodSkipPolicy.shouldSkipOutroToNext(skip: skip, episodeIndex: 0, episodeCount: 24, durationMs: 2_700_000, currentPosMs: 2_590_000)
        )
        // Outro does not trigger on final episode
        XCTAssertFalse(
            VodSkipPolicy.shouldSkipOutroToNext(skip: skip, episodeIndex: 23, episodeCount: 24, durationMs: 2_700_000, currentPosMs: 2_590_000)
        )

        // M3U8 discontinuity ad stripping
        var lines = ["#EXTM3U", "#EXT-X-VERSION:3"]
        for i in 0..<25 {
            lines.append("#EXTINF:6.0,")
            lines.append("https://cdn.example.com/main/seg\(i).ts")
        }
        lines.append("#EXT-X-DISCONTINUITY")
        for i in 0..<3 {
            lines.append("#EXTINF:5.0,")
            lines.append("https://ads.bad.com/ad/ad\(i).ts")
        }
        lines.append("#EXT-X-DISCONTINUITY")
        for i in 25..<35 {
            lines.append("#EXTINF:6.0,")
            lines.append("https://cdn.example.com/main/seg\(i).ts")
        }
        lines.append("#EXT-X-ENDLIST")
        let cleaned = LocalDecryptServer.rewriteM3u8(lines.joined(separator: "\n"), baseUrl: "https://cdn.example.com/main/index.m3u8", token: "tok", port: 8080, stripAds: true)
        XCTAssertFalse(cleaned.contains("ads.bad.com"))
        XCTAssertTrue(cleaned.contains("https://cdn.example.com/main/seg0.ts"))
        XCTAssertTrue(cleaned.contains("https://cdn.example.com/main/seg34.ts"))
    }

    func testLiveNormalizationAndParser() {
        XCTAssertEqual(LiveEngine.normalizeChannelKey("CCTV-01 综合高清"), "CCTV1")
        XCTAssertEqual(LiveEngine.normalizeChannelKey("CCTV5+ 体育赛事 HD"), "CCTV5+")
        let sample = """
        央视频道,#genre#
        CCTV-1,http://example.com/cctv1.m3u8
        卫视频道,#genre#
        湖南卫视,http://example.com/hn.m3u8
        """
        let groups = LiveEngine.parse(sample)
        XCTAssertEqual(groups.count, 2)
        XCTAssertEqual(groups[0].channels.first?.name, "CCTV-1")
    }
}

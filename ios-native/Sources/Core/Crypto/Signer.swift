// SPDX-License-Identifier: GPL-3.0-only
// Port of Signer.kt (X-Medusa / V4 & V5 / X-Helios / X-Gorgon)
import Foundation

final class HongguoSigner {
    struct SignedRequest {
        let url: String
        let headers: [String: String]
        let body: [UInt8]?
    }

    private let clock: () -> Int64
    private let device: [(String, String)]
    private let random: () -> Double
    private let processNonce: String
    private let mobileV5: Bool
    private let processStarted: Int64
    private let deviceToken: String

    init(
        clock: @escaping () -> Int64 = { Int64(Date().timeIntervalSince1970 * 1000) },
        device: [(String, String)] = VendorConstants.deviceOrdered,
        random: @escaping () -> Double = { Double.random(in: 0..<1) },
        processNonce: String? = nil,
        mobileV5: Bool = false
    ) {
        self.clock = clock
        self.device = device
        self.random = random
        let nonce: String
        if let provided = processNonce {
            nonce = provided
        } else {
            let raw = (0..<18).map { _ in UInt8.random(in: 0...255) }
            nonce = ByteUtils.encodeBase64(raw)
                .replacingOccurrences(of: "+", with: "-")
                .replacingOccurrences(of: "/", with: "_")
                .replacingOccurrences(of: "=", with: "")
        }
        self.processNonce = nonce
        self.mobileV5 = mobileV5
        self.processStarted = clock()
        if nonce.count == 25 && nonce.hasPrefix("A") {
            self.deviceToken = nonce
        } else {
            let padded = nonce + "AAAAAAAAAAAAAAAAAAAAAAAA"
            self.deviceToken = "A" + String(padded.prefix(24))
        }
    }

    private func randInt32() -> Int32 {
        Int32(truncatingIfNeeded: Int64(random() * 4294967296.0))
    }

    private func varint(_ value: UInt64) -> [UInt8] {
        var n = value
        var out = [UInt8]()
        while n > 127 {
            out.append(UInt8((n & 127) | 128))
            n >>= 7
        }
        out.append(UInt8(n))
        return out
    }

    private enum ProtoField {
        case sint(Int, Int64)
        case float(Int, Float)
        case bytes(Int, [UInt8])
        case string(Int, String)
    }

    private func proto(_ fields: [ProtoField]) -> [UInt8] {
        var out = [UInt8]()
        for field in fields {
            switch field {
            case .sint(let tag, let n):
                out.append(contentsOf: varint(UInt64(tag) << 3))
                let zz: UInt64 = n < 0 ? UInt64(bitPattern: -n &* 2 &- 1) : UInt64(bitPattern: n &* 2)
                out.append(contentsOf: varint(zz))
            case .float(let tag, let fv):
                out.append(contentsOf: varint((UInt64(tag) << 3) | 5))
                out.append(contentsOf: ByteUtils.le32(Int32(bitPattern: fv.bitPattern)))
            case .bytes(let tag, let bytes):
                if !bytes.isEmpty {
                    out.append(contentsOf: varint((UInt64(tag) << 3) | 2))
                    out.append(contentsOf: varint(UInt64(bytes.count)))
                    out.append(contentsOf: bytes)
                }
            case .string(let tag, let str):
                let bytes = Array(str.utf8)
                if !bytes.isEmpty {
                    out.append(contentsOf: varint((UInt64(tag) << 3) | 2))
                    out.append(contentsOf: varint(UInt64(bytes.count)))
                    out.append(contentsOf: bytes)
                }
            }
        }
        return out
    }

    private func getIv(_ initial: Int32, _ data: [UInt8]) -> Int32 {
        var value = initial
        for i in 0..<data.count {
            let b = Int32(data[i])
            if (i & 1) == 0 {
                let u = Int32(bitPattern: UInt32(bitPattern: value) >> 4)
                value = u ^ value ^ (value &<< 6) ^ b
            } else {
                let u = Int32(bitPattern: UInt32(bitPattern: value) >> 7)
                value = ~(u ^ value ^ (b | (value &<< 12)))
            }
        }
        return value
    }

    private func iv(_ query: [UInt8], _ body: [UInt8], _ ts: Int32) -> Int32 {
        getIv(getIv(getIv(0x20230928, query), body), ByteUtils.le32(ts))
    }

    func branch(query: String, body: [UInt8]?, ts: Int32) -> Int {
        let bodyMd5 = body.map { ByteUtils.md5($0) } ?? [UInt8](repeating: 0, count: 16)
        let v = Int(iv(ByteUtils.sm3(Array(query.utf8)), bodyMd5, ts) & 15)
        if mobileV5 { return v == 12 ? 0 : 1 }
        return v % 3
    }

    private func sumMd5(_ data: [UInt8]) -> Int32 {
        var check: Int32 = 0x20220420
        for i in 0..<12 {
            let shift: UInt32 = (i & 1) == 0 ? 3 : 5
            let temp = Int32(bitPattern: UInt32(bitPattern: check) >> shift) ^ check
            let b = Int32(data[i])
            if (i & 1) == 0 {
                check = b ^ (check &<< 7)
            } else {
                check = ~(b | (check &<< 11))
            }
            check ^= temp
        }
        return (check | 4) ^ 0x1000000
    }

    func hashF13(_ query: [UInt8], _ body: [UInt8], _ ts: Int32) -> [UInt8] {
        let v = Int(iv(query, body, ts) & 15)
        let index = v / 3
        let ivV1: Int32 = mobileV5
            ? Int32(bitPattern: 0x9d4a97c2)
            : [
                Int32(bitPattern: 0xc4a78580),
                Int32(bitPattern: 0xb3c0fd39),
                Int32(bitPattern: 0xc58c5686),
                Int32(bitPattern: 0xc9aa3ba7),
                Int32(bitPattern: 0xf5a7adf2),
                Int32(bitPattern: 0x963c2ed1),
            ][index]
        let count = ivV1 &+ ts
        let tt = VendorConstants.hashTable.map { ByteUtils.ror32($0, (count &+ 1) & 255) }
        let shift = Int((count &+ 2) & 7)
        let pad: [UInt8] = [0xfa, 0x45, 0x61, 0xd7].map { val -> UInt8 in
            UInt8(truncatingIfNeeded: (val | (val << 8)) >> shift)
        }
        let data = query + body + ByteUtils.le32(ts) + pad + ByteUtils.hex("00000000000001a0")
        var di = [Int32]()
        di.reserveCapacity(128)
        for i in stride(from: 0, to: data.count, by: 4) {
            di.append(ByteUtils.i32(data, at: i, little: false))
        }
        for i in 0..<112 {
            let x = di[i + 1]
            let y = di[i + 14]
            let ux = Int32(bitPattern: UInt32(bitPattern: x) >> 3)
            let uy = Int32(bitPattern: UInt32(bitPattern: y) >> 10)
            let s1 = ByteUtils.rol32(x, 14) ^ ByteUtils.rol32(x, 25) ^ ux
            let s2 = ByteUtils.rol32(y, 13) ^ ByteUtils.rol32(y, 15) ^ uy
            di.append(di[i] &+ di[i + 9] &+ s1 &+ s2)
        }
        let rawInitial: [Int32] = [
            0x7aba4fc8,
            0x67166507,
            0x6403fa00,
            0x340f512f,
            984304912,
            Int32(bitPattern: 0xb31e02da), // 3005047866
            Int32(bitPattern: 0xab50068d), // 2874125293
            Int32(bitPattern: 0x8049e900), // 2152413264 (0x8049ea00 -> exact check below)
        ]
        // Exact bit patterns matching Kotlin literals:
        let initialLiterals: [Int32] = [
            0x7aba4fc8,
            0x67166507,
            0x6403fa00,
            0x340f512f,
            Int32(984304912),
            Int32(truncatingIfNeeded: Int64(3005047866)),
            Int32(truncatingIfNeeded: Int64(2874125293)),
            Int32(truncatingIfNeeded: Int64(2152413264)),
        ]
        _ = rawInitial
        let initial = initialLiterals.map { ByteUtils.ror32($0, count) }
        let chosen: [Int] = mobileV5
            ? [96, 1, 3, 4, 0, 6, 5, 2, 0, 7, 7]
            : [
                [101, 5, 7, 6, 3, 2, 1, 0, 5, 4, 3],
                [96, 0, 6, 7, 5, 3, 2, 1, 5, 4, 4],
                [96, 7, 6, 2, 1, 4, 0, 5, 4, 3, 5],
                [99, 3, 6, 2, 4, 5, 1, 0, 0, 7, 6],
                [96, 0, 5, 6, 7, 3, 1, 2, 5, 4, 4],
                [100, 2, 0, 3, 5, 4, 6, 7, 2, 1, 5],
            ][index]

        var d = initial
        for i in 0..<chosen[0] {
            let base = ivV1 &+ Int32(i)
            let n1 = ((d[chosen[3]] ^ d[chosen[4]]) & d[chosen[1]]) ^ d[chosen[3]]
            let n2 = ByteUtils.rol32(d[chosen[1]], 26) ^ ByteUtils.rol32(d[chosen[1]], 21) ^ ByteUtils.rol32(d[chosen[1]], 7)
            let n4 = di[Int(base & 127)] &+ n1 &+ n2 &+ tt[Int(base & 63)] &+ d[chosen[5]]
            let n5 = ByteUtils.rol32(d[chosen[2]], 30) ^ ByteUtils.rol32(d[chosen[2]], 19) ^ ByteUtils.rol32(d[chosen[2]], 10)
            let n6 = (d[chosen[2]] & d[chosen[6]]) | ((d[chosen[2]] | d[chosen[6]]) & d[chosen[7]])
            let old = d[chosen[9]]
            let last = d.remove(at: 7)
            d.insert(last, at: 0)
            d[chosen[10]] = n5 &+ n6 &+ n4
            d[chosen[8]] = old &+ n4
        }
        var ret = [UInt8]()
        ret.reserveCapacity(32)
        for i in 0..<8 { ret.append(contentsOf: ByteUtils.be32(d[i] &+ initial[i])) }
        let folded = ByteUtils.xor(Array(ret[0..<16]), Array(ret[16..<32]))
        let tail = sumMd5(folded) | (mobileV5 ? 0x20 : 0)
        return folded + ByteUtils.le32(tail)
    }

    func gorgon(query: String, body: [UInt8]?, ts: Int32, random randVal: Int) -> String {
        let qMd5 = Array(ByteUtils.md5(Array(query.utf8)).prefix(4))
        let bMd5 = body.map { Array(ByteUtils.md5($0).prefix(4)) } ?? [0, 0, 0, 0]
        let input = qMd5 + bMd5 + [0, 0, 0, 0] + ByteUtils.le32(67503104) + ByteUtils.be32(ts)
        let key = [0x4a, 0x40, 0x16, (randVal >> 8) & 255, 0x47, 0x6c, 1, randVal & 255]
        var s = Array(0..<256)
        var j = 0
        for i in 0..<256 {
            j = (j + s[i] + key[i % 8]) & 255
            s[i] = s[j]
        }
        j = 0
        var out = [UInt8](repeating: 0, count: input.count)
        for n in 0..<input.count {
            let i = n + 1
            j += s[i]
            let y = s[j & 255]
            s[i] = y
            out[n] = input[n] ^ UInt8(s[(y + y) & 255] & 255)
        }
        for i in 0..<out.count {
            let val = ((Int(out[i]) >> 4) | (Int(out[i]) << 4)) & 255
            let next = Int(out[(i + 1) < out.count ? (i + 1) : 0])
            let reversed = ByteUtils.reverseBits8(UInt8((next ^ val) & 255))
            out[i] = ~(reversed ^ 20)
        }
        let head = ByteUtils.hex("8404") + [UInt8(randVal & 255), UInt8((randVal >> 8) & 255), 0x40, 1]
        return ByteUtils.hexString(head + out)
    }

    private func deviceProto(_ identity: [(String, String)]?) -> [UInt8] {
        let who = identity ?? device
        let did = VendorConstants.value(for: "device_id", in: who)
        return proto([
            .sint(1, 1), .sint(2, 2), .string(3, "8662"), .string(4, did),
            .string(5, processNonce), .string(6, "!noperm!"),
            .sint(7, -888888), .sint(8, -888888), .sint(9, 3), .sint(10, -888888),
            .string(11, "!notset!"), .string(12, "Asia/Shanghai,8"), .string(13, "zh_CN"), .sint(14, 4),
            .float(16, 0), .float(17, 0), .float(18, 0), .float(19, 0), .float(20, 0), .float(21, 0),
            .string(22, "16"), .sint(23, 41), .sint(24, 36),
            .sint(25, processStarted), .sint(26, processStarted),
            .sint(27, processStarted), .sint(28, processStarted),
            .sint(29, -1), .string(30, "25053RT47C"), .string(31, "Redmi"),
            .string(32, "25053RT47C"), .string(33, "25053RT47C"), .string(34, "Xiaomi"),
            .string(35, "Redmi"), .string(36, "Redmi"), .sint(38, 31),
        ])
    }

    private func xmxor(_ data: [UInt8], _ key: [UInt8]) -> [UInt8] {
        var encoded = [Int](repeating: 0, count: data.count)
        for i in 0..<data.count {
            let at = (i * 4) & 28
            let d0 = Int(key[at])
            let d1 = Int(key[at + 1])
            let v = Int(data[i])
            var d2 = (((v << 4) | (v >> 4)) & 255) + d0
            d2 = (~d2) ^ d1
            d2 = (((d2 & 255) << 3) | ((d2 & 255) >> 5)) & 255
            d2 = (d2 + d1) & 255
            d2 = (d2 ^ d0) & 255
            encoded[data.count - i - 1] = (~d2) & 255
        }
        let n = encoded.count
        let last = encoded[n - 1] ^ encoded[n - 2]
        let first = encoded[0]
        encoded[0] = ((~last) + first) & 255
        encoded[1] = ((encoded[0] ^ encoded[n - 1] ^ 254) + encoded[1]) & 255
        let rot1 = ((encoded[1] << 3) | (encoded[1] >> 5)) & 255
        encoded[2] = (encoded[2] + ((last - first) ^ rot1 ^ 2)) & 255
        if n > 4 {
            for i in 0..<(n - 4) {
                let rot2 = ((encoded[i + 2] << 3) | (encoded[i + 2] >> 5)) & 255
                let temp = rot2 ^ encoded[i + 1] ^ (i + 3)
                encoded[i + 3] = ((~temp) + encoded[i + 3]) & 255
            }
        }
        encoded[n - 1] = encoded[n - 1] ^ encoded[n - 2]
        var tailSum = 0
        for i in 1..<n { tailSum += encoded[i] }
        encoded[0] = ((encoded[0] ^ encoded[1]) + tailSum) & 255
        return encoded.map { UInt8($0 & 255) }
    }

    func medusa(url: String, body: [UInt8]?, ts: Int32, identity: [(String, String)]? = nil) -> String {
        if mobileV5 { return medusaV5(url: url, body: body, ts: ts, who: identity ?? device) }
        let who = identity ?? device
        let bodyMd5 = body.map { ByteUtils.md5($0) } ?? [UInt8](repeating: 0, count: 16)
        let queryStr = url.contains("?") ? String(url.split(separator: "?", maxSplits: 1)[1]) : url
        let query = Array(queryStr.utf8)
        let querySm3 = ByteUtils.sm3(query)
        let queryBodyTs = hashF13(querySm3, bodyMd5, ts)
        let nested = proto([
            .sint(1, 111), .sint(2, 10), .sint(3, 694367), .sint(5, 586952199),
        ])
        let messageRand = Int64(UInt32(bitPattern: randInt32()))
        let envLaunch = Int64(Int(random() * 21.0) + 100)
        let envPid = Int64(Int(random() * 2000.0) + 10001)
        let version = VendorConstants.value(for: "version_name", in: who)
        let env = proto([
            .sint(1, envLaunch), .sint(2, 146331399), .sint(3, 146331396),
            .sint(5, 7), .string(6, "v04.06.04.03-bugfix"), .sint(7, envPid),
            .bytes(12, deviceProto(who)),
            .bytes(13, proto([.sint(1, clock() / 1000), .sint(2, -2), .sint(4, 200)])),
            .string(14, version),
        ])
        let queryHash = ByteUtils.sm3(query + bodyMd5 + Array("none".utf8))
        let message = proto([
            .bytes(1, ByteUtils.hex("f7e85ffad7d7dc3bd62ac87057cf6118")),
            .sint(2, 3), .sint(3, messageRand), .string(4, "8662"),
            .string(5, VendorConstants.value(for: "device_id", in: who)),
            .string(6, "1588093228"), .string(7, version),
            .string(8, "v04.06.04-ml-android"), .sint(9, 67503104),
            .bytes(10, ByteUtils.hex("4001000000000000")),
            .sint(12, Int64(ts)), .bytes(13, queryBodyTs), .bytes(14, Array(querySm3.prefix(6))),
            .bytes(15, nested), .string(16, processNonce), .sint(17, Int64(ts)),
            .bytes(19, queryHash), .string(20, "none"), .sint(21, 312), .bytes(23, env),
            .string(24, #"{"cmr":16777216,"cmr2":16777216,"un_h":1879194040,"vpn":0,"kd":0,"fkd":3672518972,"pd":-1872573247,"dyn":"","do":0,"tk":true}"#),
        ])
        let r = randInt32()
        let signKey = ByteUtils.hex("8ebdfa3806ecc5cee79423e6029ed82540bc2218bb7eaef71cb691f7aa8aa2f5")
        let hash = ByteUtils.sm3(signKey + ByteUtils.le32(r) + signKey)
        let d1 = (r >> 16) & 255
        let rUshr24 = Int32(bitPattern: UInt32(bitPattern: r) >> 24)
        let seedVal = ~(((d1 &<< 11) | rUshr24) ^ (d1 >> 5) ^ d1)
        let seed = ByteUtils.le32(seedVal)
        var transformed = Array((ByteUtils.hex("4001000000000000") + xmxor(message, hash)).reversed())
        for i in 0..<transformed.count {
            transformed[i] ^= seed[(~i) & 3]
        }
        let check = ((Int32(querySm3[0]) & 63) << 14) | 0x18000001 | ((Int32(queryBodyTs[0]) & 63) << 8)
        let packed: [UInt8] = [0x35] +
            ByteUtils.le32(randInt32()) +
            ByteUtils.le32(check) +
            transformed +
            [UInt8(truncatingIfNeeded: r >> 16), UInt8(truncatingIfNeeded: r >> 24)]
        let encrypted = AesV3(key: ByteUtils.hex("f1593376766ea98d34f31b057a9d5be4"), timestamp: ts, v5: false)
            .encrypt(packed, iv: ByteUtils.hex("1fe109a4125283f418de9e051a969e12"))
        let versionBytes = ByteUtils.hex("03000000f7e85ffad7d7dc3bd62ac87057cf6118")
        var prefix = [UInt8]()
        for i in stride(from: 0, to: 20, by: 4) {
            prefix.append(contentsOf: ByteUtils.le32(ByteUtils.i32(versionBytes, at: i, little: true) ^ ts))
        }
        return ByteUtils.encodeBase64(prefix + [UInt8(truncatingIfNeeded: r), UInt8(truncatingIfNeeded: r >> 8), 0, 1] + encrypted)
    }

    private func medusaV5(url: String, body: [UInt8]?, ts: Int32, who: [(String, String)]) -> String {
        let queryStr = url.contains("?") ? String(url.split(separator: "?", maxSplits: 1)[1]) : url
        let query = ByteUtils.sm3(Array(queryStr.utf8))
        let bodyMd5 = body.map { ByteUtils.md5($0) } ?? [UInt8](repeating: 0, count: 16)
        let f13 = hashF13(query, bodyMd5, ts)
        let flags = [UInt8](repeating: 0, count: 8)
        let version = VendorConstants.value(for: "version_name", in: who)
        let rawBrand = VendorConstants.value(for: "device_brand", in: who)
        let brand = rawBrand.isEmpty ? "HONOR" : rawBrand
        let type = VendorConstants.value(for: "device_type", in: who)
        let envLaunch = Int64(Int(random() * 21.0) + 100)
        let envPid = Int64(Int(random() * 2000.0) + 10001)
        let deviceInfo = proto([
            .sint(1, 1), .sint(2, 2), .string(3, "8662"), .string(4, VendorConstants.value(for: "device_id", in: who)),
            .string(5, deviceToken), .string(6, "!noperm!"),
            .sint(7, -888888), .sint(8, -888888), .sint(9, 3), .sint(10, -888888),
            .string(11, "!notset!"), .string(12, "Asia/Shanghai,8"), .string(13, "zh_CN"), .sint(14, 4),
            .float(16, 0), .float(17, 0), .float(18, 0), .float(19, 0), .float(20, 0), .float(21, 0),
            .string(22, VendorConstants.value(for: "os_version", in: who)), .sint(23, 41), .sint(24, 36),
            .sint(25, processStarted), .sint(26, processStarted),
            .sint(27, processStarted), .sint(28, clock()),
            .sint(29, -1), .string(30, type), .string(31, brand), .string(32, type), .string(33, type),
            .string(34, brand), .string(35, brand), .string(36, brand), .sint(38, 31),
        ])
        let env = proto([
            .sint(1, envLaunch), .sint(2, 247235599), .sint(3, 247235596),
            .sint(5, 7), .string(6, "v04.10.03.04-bugfix"), .sint(7, envPid),
            .string(8, VendorConstants.value(for: "channel", in: who)), .bytes(12, deviceInfo),
            .bytes(13, proto([.sint(1, Int64(ts)), .sint(2, -2), .sint(4, 200)])),
            .string(14, version),
        ])
        let message = proto([
            .bytes(1, V5Constants.magic), .sint(2, 5), .sint(3, Int64(UInt32(bitPattern: randInt32()))),
            .string(4, "8662"), .string(5, VendorConstants.value(for: "device_id", in: who)), .string(6, V5Constants.license),
            .string(7, version), .string(8, "v04.10.03-ml-android"), .sint(9, 0x040a0300),
            .bytes(10, flags), .sint(12, Int64(ts)), .bytes(13, f13), .bytes(14, Array(query.prefix(6))),
            .bytes(15, proto([.sint(1, 305), .sint(2, 4), .sint(3, 694367), .sint(5, 1621072674)])),
            .string(16, deviceToken),
            .sint(17, Int64(ts)), .string(20, "none"), .sint(21, V5Constants.field21), .bytes(23, env),
            .string(24, #"{"cmr":16777216,"cmr2":16777216,"un_h":11,"vpn":0,"kd":0,"dyn":"","do":1,"tk":true}"#),
        ])
        let nonce = randInt32()
        let key = V5Constants.signKey
        let hash = ByteUtils.sm3(key + ByteUtils.le32(nonce) + key)
        let uNonce = UInt32(bitPattern: nonce)
        let high = Int32((uNonce >> 16) & 255)
        let uNonce24 = Int32(uNonce >> 24)
        let seedVal = ~(((high &<< 11) | uNonce24) ^ (high >> 5) ^ high)
        let seed = ByteUtils.le32(seedVal)
        var transformed = Array((flags + xmxor(message, hash)).reversed())
        for i in 0..<transformed.count {
            transformed[i] ^= seed[(~i) & 3]
        }
        let check = 0x18000001 | ((Int32(query[0]) & 63) << 14) | ((Int32(f13[0]) & 63) << 8)
        let packed: [UInt8] = [0xca] +
            ByteUtils.le32(randInt32()) +
            ByteUtils.le32(check) +
            transformed +
            [UInt8((uNonce >> 16) & 255), UInt8((uNonce >> 24) & 255)]
        let encrypted = AesV3(key: ByteUtils.md5(Array(key[0..<16])), timestamp: ts, v5: true)
            .encrypt(packed, iv: ByteUtils.md5(Array(key[16..<32])))
        var prefix = ByteUtils.le32(5) + V5Constants.magic
        let tsLe = ByteUtils.le32(ts)
        for i in 0..<prefix.count { prefix[i] ^= tsLe[i & 3] }
        return ByteUtils.encodeBase64(prefix + [UInt8(uNonce & 255), UInt8((uNonce >> 8) & 255), 0, 1] + encrypted)
    }

    func helios(ts: Int32) -> String {
        let randVal = randInt32()
        let ascii = Array(ByteUtils.hexString(ByteUtils.md5(ByteUtils.le32(randVal) + Array("8662".utf8))).utf8)
        var words: [UInt64] = (0..<4).map { ByteUtils.u64(ascii, at: $0 * 8, little: true) }
        var table: [UInt64] = [words[0]]
        var b0 = words.removeFirst()
        var b8 = words.removeFirst()
        for i in 0..<34 {
            var x8 = (ByteUtils.ror64(b8, 8) &+ b0) ^ UInt64(i)
            words.append(x8)
            x8 ^= ByteUtils.ror64(b0, 61)
            table.append(x8)
            b0 = x8
            b8 = words.removeFirst()
        }
        let license = mobileV5 ? V5Constants.license : "1588093228"
        let text = Array("\(ts)-\(license)-8662".utf8)
        let padding = 16 - (text.count % 16)
        let data = text + [UInt8](repeating: UInt8(padding), count: padding)
        var output = ByteUtils.le32(randVal)
        for at in stride(from: 0, to: data.count, by: 16) {
            var a = ByteUtils.u64(data, at: at, little: true)
            var b = ByteUtils.u64(data, at: at + 8, little: true)
            for i in 0..<34 {
                b = table[i] ^ (a &+ ByteUtils.ror64(b, 8))
                a = b ^ ByteUtils.ror64(a, 61)
            }
            output.append(contentsOf: ByteUtils.le64(a))
            output.append(contentsOf: ByteUtils.le64(b))
        }
        return ByteUtils.encodeBase64(output)
    }

    func sign(
        base: String,
        values: [(String, String)],
        body: [UInt8]? = nil,
        identity: [(String, String)]? = nil,
        playback: Bool = false
    ) -> SignedRequest {
        let now = clock()
        let ts = Int32(now / 1000)
        for offset in 0...127 {
            let ticket = now + Int64(offset)
            let merged = VendorConstants.mergeOrdered(values, [("ts", String(ts)), ("_rticket", String(ticket))])
            let query = Self.encode(merged)
            if branch(query: query, body: body, ts: ts) == 0 {
                let url = "\(base)?\(query)"
                let randVal = Int(random() * 65536.0)
                var headers: [String: String] = [
                    "User-Agent": playback ? VendorConstants.playerUA : (body != nil ? VendorConstants.videoUA : VendorConstants.appUA),
                    "Accept": "application/json; charset=utf-8,application/x-protobuf",
                    "x-ss-req-ticket": String(ticket),
                    "sdk-version": "2",
                    "x-xs-from-web": "0",
                    "x-khronos": String(ts),
                    "x-ladon": ByteUtils.encodeBase64(ByteUtils.be32(ts)),
                    "x-argus": ByteUtils.encodeBase64(ByteUtils.le32(ts)),
                    "x-gorgon": gorgon(query: query, body: body, ts: ts, random: randVal),
                    "x-helios": helios(ts: ts),
                    "x-medusa": medusa(url: url, body: body, ts: ts, identity: identity),
                    "x-tt-dt": "",
                ]
                if !playback {
                    headers["x-tt-request-tag"] = "t=0;n=0"
                    headers["passport-sdk-version"] = "50561"
                } else {
                    headers["x-tt-store-region"] = "cn"
                    headers["x-tt-store-region-src"] = "did"
                }
                if let b = body {
                    headers["Content-Type"] = "application/json; charset=UTF-8"
                    if !playback {
                        headers["x-vc-bdturing-sdk-version"] = "3.7.2.cn"
                        headers["x-ss-stub"] = ByteUtils.hexString(ByteUtils.md5(b), uppercase: true)
                    }
                }
                return SignedRequest(url: url, headers: headers, body: body)
            }
        }
        fatalError("Failed to find branch 0 for request signature")
    }

    func signPlayback(
        base: String,
        values: [(String, String)],
        body: [UInt8]? = nil,
        now: Int64? = nil
    ) -> SignedRequest {
        let nowMs = now ?? clock()
        let ts = Int32(nowMs / 1000)
        for offset in 0...1023 {
            let ticket = nowMs + Int64(offset)
            let merged = VendorConstants.mergeOrdered(values, [("_rticket", String(ticket))])
            let query = Self.encode(merged)
            if branch(query: query, body: body, ts: ts) != 0 { continue }
            let url = "\(base)?\(query)"
            var headers: [String: String] = [
                "User-Agent": VendorConstants.playerUA,
                "Accept": "application/json; charset=utf-8,application/x-protobuf",
                "x-ss-req-ticket": String(ticket),
                "sdk-version": "2",
                "x-xs-from-web": "0",
                "x-khronos": String(ts),
                "x-ladon": ByteUtils.encodeBase64(ByteUtils.be32(ts)),
                "x-argus": ByteUtils.encodeBase64(ByteUtils.le32(ts)),
                "x-gorgon": gorgon(query: query, body: body, ts: ts, random: Int(random() * 65536.0)),
                "x-helios": helios(ts: ts),
                "x-medusa": medusa(url: url, body: body, ts: ts, identity: mobileV5 ? merged : nil),
            ]
            if mobileV5 {
                headers = headers.filter { ["x-khronos", "x-helios", "x-medusa"].contains($0.key) }
            }
            if let b = body {
                headers["Content-Type"] = "application/json; charset=utf-8"
                headers["x-ss-stub"] = ByteUtils.hexString(ByteUtils.md5(b), uppercase: true)
            }
            return SignedRequest(url: url, headers: headers, body: body)
        }
        fatalError("Failed to find branch 0 for playback signature")
    }

    static func encode(_ values: [(String, String)]) -> String {
        values.map { "\(encode($0.0))=\(encode($0.1))" }.joined(separator: "&")
    }

    /// Matches Java `URLEncoder.encode(value, "UTF-8").replace("+", "%20").replace("%7E", "~")`.
    static func encode(_ value: String) -> String {
        var out = ""
        out.reserveCapacity(value.utf8.count * 2)
        for byte in value.utf8 {
            let isUnreserved =
                (byte >= 0x41 && byte <= 0x5A) || // A-Z
                (byte >= 0x61 && byte <= 0x7A) || // a-z
                (byte >= 0x30 && byte <= 0x39) || // 0-9
                byte == 0x2D || byte == 0x5F || byte == 0x2E || byte == 0x7E || byte == 0x2A // - _ . ~ *
            if isUnreserved {
                out.append(Character(UnicodeScalar(byte)))
            } else {
                let hexChars = Array("0123456789ABCDEF".utf8)
                out.append("%")
                out.append(Character(UnicodeScalar(hexChars[Int(byte >> 4)])))
                out.append(Character(UnicodeScalar(hexChars[Int(byte & 0x0f)])))
            }
        }
        return out
    }
}

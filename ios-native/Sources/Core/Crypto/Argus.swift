// SPDX-License-Identifier: GPL-3.0-only
// Port of Argus.kt (x-argus / x-ladon / x-gorgon / Simon / ProtoBuf)
import Foundation

final class ArgusProtoBuf {
    private enum Value {
        case varint(UInt64)
        case blob([UInt8])
    }
    private var fields: [(Int, Value)] = []

    @discardableResult func putVarint(_ idx: Int, _ v: UInt64) -> ArgusProtoBuf {
        fields.append((idx, .varint(v)))
        return self
    }
    @discardableResult func putUtf8(_ idx: Int, _ s: String) -> ArgusProtoBuf {
        fields.append((idx, .blob(Array(s.utf8))))
        return self
    }
    @discardableResult func putBytes(_ idx: Int, _ data: [UInt8]) -> ArgusProtoBuf {
        fields.append((idx, .blob(data)))
        return self
    }
    @discardableResult func putProtobuf(_ idx: Int, _ nested: ArgusProtoBuf) -> ArgusProtoBuf {
        fields.append((idx, .blob(nested.toBuf())))
        return self
    }

    func toBuf() -> [UInt8] {
        var out = [UInt8]()
        for (tag, val) in fields {
            switch val {
            case .varint(let v):
                Self.writeVarint(&out, UInt64(tag) << 3)
                Self.writeVarint(&out, v)
            case .blob(let b):
                Self.writeVarint(&out, (UInt64(tag) << 3) | 2)
                Self.writeVarint(&out, UInt64(b.count))
                out.append(contentsOf: b)
            }
        }
        return out
    }

    private static func writeVarint(_ dst: inout [UInt8], _ v: UInt64) {
        var n = v & 0xffffffff
        while n >= 128 {
            dst.append(UInt8((n & 127) | 128))
            n >>= 7
        }
        dst.append(UInt8(n & 127))
    }
}

enum SimonCipher {
    private static let z: UInt64 = 0x3DC94C3A046D678B

    static func keyExpansion(_ k: [UInt64]) -> [UInt64] {
        var key = [UInt64](repeating: 0, count: 72)
        for i in 0..<4 { key[i] = k[i] }
        for i in 4..<72 {
            var tmp = ByteUtils.ror64(key[i - 1], 3)
            tmp ^= key[i - 3]
            tmp ^= ByteUtils.ror64(tmp, 1)
            let bit = (z >> UInt64((i - 4) % 62)) & 1
            key[i] = (~key[i - 4]) ^ tmp ^ bit ^ 3
        }
        return key
    }

    static func encrypt(_ xInput: UInt64, _ x1Input: UInt64, _ k: [UInt64]) -> (UInt64, UInt64) {
        let key = keyExpansion(k)
        var xi = xInput
        var xi1 = x1Input
        for roundKey in key {
            let tmp = xi1
            let f = ByteUtils.rol64(xi1, 1) & ByteUtils.rol64(xi1, 8)
            xi1 = xi ^ f ^ ByteUtils.rol64(xi1, 2) ^ roundKey
            xi = tmp
        }
        return (xi, xi1)
    }
}

enum ArgusSigner {
    private static let signKey = ByteUtils.hex("fc78e0a9657a0c748ce51559903ccf03510e51d3cff232d71343e88a321c5304")
    private static let aesKey = ByteUtils.hex("d31e3718288a1027baab59f146a09a9c")
    private static let aesIV = ByteUtils.hex("ea180a0336ed352fcd24e4d50018ae54")
    private static let magic8: [UInt8] = [0xf2, 0xf7, 0xfc, 0xff, 0xf2, 0xf7, 0xfc, 0xff]
    private static let tail9: [UInt8] = [0xea, 0xfb, 0x2c, 0xfe, 0x85, 0x68, 0x51, 0x91, 0x54]

    static func bodyHash(_ stubHex: String) -> [UInt8] {
        if stubHex.isEmpty { return Array(ByteUtils.sm3([UInt8](repeating: 0, count: 16)).prefix(6)) }
        if stubHex.count % 2 == 0 {
            return Array(ByteUtils.sm3(ByteUtils.hex(stubHex)).prefix(6))
        }
        return Array(ByteUtils.sm3([]).prefix(6))
    }

    static func queryHash(_ query: String) -> [UInt8] {
        if query.isEmpty { return Array(ByteUtils.sm3([UInt8](repeating: 0, count: 16)).prefix(6)) }
        return Array(ByteUtils.sm3(Array(query.utf8)).prefix(6))
    }

    private static func pkcs7Align(_ data: inout [UInt8]) {
        let pad = 16 - (data.count % 16)
        data.append(contentsOf: [UInt8](repeating: UInt8(pad), count: pad))
    }

    private static func simonEncryptPadded(_ protobuf: [UInt8]) -> [UInt8] {
        let key = (0..<4).map { ByteUtils.u64(signKey, at: $0 * 8, little: true) }
        let blocks = protobuf.count / 16
        var out = [UInt8](repeating: 0, count: blocks * 16)
        for i in 0..<blocks {
            let base = i * 16
            let (c0, c1) = SimonCipher.encrypt(
                ByteUtils.u64(protobuf, at: base, little: true),
                ByteUtils.u64(protobuf, at: base + 8, little: true),
                key
            )
            let b0 = ByteUtils.le64(c0)
            let b1 = ByteUtils.le64(c1)
            for j in 0..<8 {
                out[base + j] = b0[j]
                out[base + 8 + j] = b1[j]
            }
        }
        return out
    }

    static func sign(
        query: String,
        stubHex: String,
        ts: Int64,
        aid: Int64,
        licenseId: Int64,
        deviceId: String,
        installId: String,
        randField: Int32
    ) -> String {
        let bean = ArgusProtoBuf()
        bean.putVarint(1, 1_077_940_818)
        bean.putVarint(2, 2)
        bean.putVarint(3, UInt64(UInt32(bitPattern: randField)))
        bean.putUtf8(4, String(aid == 0 ? 1967 : aid))
        bean.putUtf8(5, deviceId)
        bean.putUtf8(6, String(licenseId == 0 ? 1_611_921_764 : licenseId))
        bean.putUtf8(7, queryParam(query, "version_name") ?? "")
        bean.putUtf8(8, "v04.04.05-ov-android")
        bean.putVarint(9, 134_744_640)
        bean.putBytes(10, [UInt8](repeating: 0, count: 8))
        bean.putVarint(11, 0)
        bean.putVarint(12, (UInt64(bitPattern: ts) << 1) & 0xffffffff)
        bean.putBytes(13, bodyHash(stubHex))
        bean.putBytes(14, queryHash(query))
        let sub15 = ArgusProtoBuf()
        sub15.putVarint(1, 1).putVarint(2, 1).putVarint(3, 1).putVarint(7, 0xC792ECCC)
        bean.putProtobuf(15, sub15)
        bean.putUtf8(16, installId)
        bean.putUtf8(20, "none")
        bean.putVarint(21, 738)
        let sub23 = ArgusProtoBuf()
        sub23.putUtf8(1, "NX551J").putVarint(2, 8196).putVarint(4, 0x80E0D800)
        bean.putProtobuf(23, sub23)
        bean.putVarint(25, 2)

        var protobuf = bean.toBuf()
        pkcs7Align(&protobuf)
        let encPb = simonEncryptPadded(protobuf)

        let un = magic8 + encPb + tail9
        var buf = [UInt8](repeating: 0, count: un.count)
        for i in 0..<8 { buf[i] = magic8[i] }
        for i in 8..<un.count { buf[i] = un[i] ^ magic8[i % 8] }
        buf.reverse()
        buf.append(UInt8(ascii: "a"))
        buf.append(UInt8(ascii: "o"))
        pkcs7Align(&buf)
        let encrypted = ByteUtils.aesCBC(encrypt: true, pkcs7: false, key: aesKey, iv: aesIV, data: buf)
        return ByteUtils.encodeBase64([0xf2, 0x81] + encrypted)
    }

    static func queryParam(_ query: String, _ name: String) -> String? {
        for part in query.split(separator: "&", omittingEmptySubsequences: false) {
            let s = String(part)
            if let eq = s.firstIndex(of: "=") {
                let k = decodeForm(String(s[..<eq]))
                if k == name { return decodeForm(String(s[s.index(after: eq)...])) }
            } else if decodeForm(s) == name {
                return ""
            }
        }
        return nil
    }

    private static func decodeForm(_ value: String) -> String {
        value.replacingOccurrences(of: "+", with: " ").removingPercentEncoding ?? value
    }
}

enum LadonSigner {
    static func encrypt(khronos: Int64, lcId: Int64, aid: Int64, randomBytes: [UInt8]) -> String {
        let data = Array("\(khronos)-\(lcId)-\(aid)".utf8)
        let md5Hex = ByteUtils.hexString(ByteUtils.md5(randomBytes + Array(String(aid).utf8)))
        let ht = expandTable(md5Hex)
        let size = data.count
        let pad = 16 - (size % 16)
        let input = data + [UInt8](repeating: UInt8(pad), count: pad)
        var out = [UInt8]()
        out.reserveCapacity(input.count)
        for i in stride(from: 0, to: input.count, by: 16) {
            out.append(contentsOf: encryptBlock(ht, input, at: i))
        }
        return ByteUtils.encodeBase64(randomBytes + out)
    }

    private static func expandTable(_ md5Hex: String) -> [UInt64] {
        var ht = [UInt8](repeating: 0, count: 288)
        let src = Array(md5Hex.utf8)
        for i in 0..<min(32, src.count) { ht[i] = src[i] }
        var b0 = ByteUtils.u64(ht, at: 0, little: true)
        var b8 = ByteUtils.u64(ht, at: 8, little: true)
        var temp: [UInt64] = [
            ByteUtils.u64(ht, at: 16, little: true),
            ByteUtils.u64(ht, at: 24, little: true),
        ]
        var head = 0
        for i in 0..<34 {
            var x8 = ByteUtils.ror64(b8, 8) &+ b0
            x8 ^= UInt64(i)
            temp.append(x8)
            x8 ^= ByteUtils.rol64(b0, 3)
            for j in 0..<8 { ht[(i + 1) * 8 + j] = UInt8((x8 >> UInt64(j * 8)) & 255) }
            b0 = x8
            b8 = temp[head]
            head += 1
        }
        return (0..<36).map { ByteUtils.u64(ht, at: $0 * 8, little: true) }
    }

    private static func encryptBlock(_ ht: [UInt64], _ data: [UInt8], at: Int) -> [UInt8] {
        var data0 = ByteUtils.u64(data, at: at, little: true)
        var data1 = ByteUtils.u64(data, at: at + 8, little: true)
        for i in 0..<34 {
            data1 = ht[i] ^ (data0 &+ ByteUtils.ror64(data1, 8))
            data0 = data1 ^ ByteUtils.rol64(data0, 3)
        }
        return ByteUtils.le64(data0) + ByteUtils.le64(data1)
    }
}

enum Gorgon8404 {
    static func generate(param: String, ts: Int64, rand1: Int, rand2: Int) -> String {
        let sum = ByteUtils.md5(Array(param.utf8))
        var data = Array(sum.prefix(4)) + [0, 0, 0, 0, 0, 1, 7, 4] + ByteUtils.be32(Int32(truncatingIfNeeded: ts))
        var table = Array(0..<256)
        let key = [74, 0, 22, rand2, 71, 108, 0, rand1]
        var j = 0
        for i in 0..<256 {
            j = (j + table[i] + key[i & 7]) & 255
            table[i] = table[j]
        }
        let dlen = data.count
        var k: Int32 = 0
        for i in 1...dlen {
            let idx = ((((i - 1) ^ 1) + ((i - 1) & 1)) << 1) & 255
            let tableVal = Int32(table[idx])
            let xorVal = k ^ tableVal
            k = ((k | tableVal) &<< 1) &- xorVal
            let idx2 = Int(k & 255)
            table[idx] = table[idx2]
            let encIdx = ((table[idx2] | table[idx2]) + (table[idx2] & table[idx2])) & 255
            data[i - 1] = data[i - 1] ^ UInt8(table[encIdx] & 255)
        }
        let lenInv = ~Int32(dlen)
        for i in 1...dlen {
            var value = Int32(data[i - 1])
            value = ((value >> 4) & 15) | ((value & 15) << 4)
            data[i - 1] = UInt8(value & 255)
            if i == dlen {
                data[i - 1] = UInt8((Int32(data[i - 1]) ^ Int32(data[0])) & 255)
            } else {
                let next = Int32(data[i])
                data[i - 1] = UInt8(((value | next) &- (value & next)) & 255)
            }
            value = Int32(data[i - 1])
            let t1 = Int32(bitPattern: 0xffffffaa) & (value &<< 1)
            let t2: Int32 = 85 & (value >> 1)
            value = t1 | t2
            let t3 = value &<< 2
            let t4: Int32 = 51 & (value >> 2)
            var mix = (t3 & Int32(-0x31)) | t4
            let high = (mix >> 4) & 15
            let low = mix & 0x0fffffff
            mix = (low &<< 4) | high
            value = mix ^ lenInv
            data[i - 1] = UInt8(value & 255)
        }
        let prefix: [UInt8] = [132, 4, UInt8(rand1 & 255), UInt8(rand2 & 255), 0, 0]
        return ByteUtils.hexString(prefix + data)
    }
}

enum PlayerEndpointSigner {
    static let licenseId: Int64 = 1_611_921_764

    static func headers(query: String, body: [UInt8]?, ts: Int64 = Int64(Date().timeIntervalSince1970)) -> [String: String] {
        let aid = ArgusSigner.queryParam(query, "aid").flatMap(Int64.init) ?? 1967
        let stub = (body != nil && !(body!.isEmpty)) ? ByteUtils.hexString(ByteUtils.md5(body!)) : ""
        let ladonRand = (0..<4).map { _ in UInt8.random(in: 0...255) }
        var out: [String: String] = [
            "x-ss-req-ticket": String(ts * 1000),
            "x-khronos": String(ts),
            "x-ladon": LadonSigner.encrypt(khronos: ts, lcId: licenseId, aid: aid, randomBytes: ladonRand),
            "x-argus": ArgusSigner.sign(
                query: query,
                stubHex: stub,
                ts: ts,
                aid: aid,
                licenseId: licenseId,
                deviceId: ArgusSigner.queryParam(query, "device_id") ?? "",
                installId: "",
                randField: Int32.random(in: Int32.min...Int32.max)
            ),
        ]
        if !stub.isEmpty { out["x-ss-stub"] = stub }
        return out
    }

    static func registrationHeaders(query: String, body: [UInt8]?, ts: Int64 = Int64(Date().timeIntervalSince1970)) -> [String: String] {
        var h = headers(query: query, body: body, ts: ts)
        h["x-gorgon"] = Gorgon8404.generate(
            param: query,
            ts: ts,
            rand1: Int.random(in: 0..<256),
            rand2: Int.random(in: 0..<256)
        )
        return h
    }
}

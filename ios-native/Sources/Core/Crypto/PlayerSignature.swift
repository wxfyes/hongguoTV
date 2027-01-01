// SPDX-License-Identifier: GPL-3.0-only
// Port of PlayerSignature.kt and CommentSignature.kt
import Foundation

final class PlayerSignatureV2 {
    private func proto(_ fields: [(Int, Any)]) -> [UInt8] {
        var out = [UInt8]()
        func writeVarint(_ value: UInt64) {
            var n = value
            while (n >> 7) != 0 {
                out.append(UInt8((n & 127) | 128))
                n >>= 7
            }
            out.append(UInt8(n))
        }
        for (tag, val) in fields {
            if let num = val as? Int64 {
                writeVarint(UInt64(tag) << 3)
                writeVarint(UInt64(bitPattern: num))
            } else if let num = val as? Int {
                writeVarint(UInt64(tag) << 3)
                writeVarint(UInt64(bitPattern: Int64(num)))
            } else if let num = val as? UInt64 {
                writeVarint(UInt64(tag) << 3)
                writeVarint(num)
            } else if let bytes = val as? [UInt8] {
                writeVarint((UInt64(tag) << 3) | 2)
                writeVarint(UInt64(bytes.count))
                out.append(contentsOf: bytes)
            } else if let str = val as? String {
                let bytes = Array(str.utf8)
                writeVarint((UInt64(tag) << 3) | 2)
                writeVarint(UInt64(bytes.count))
                out.append(contentsOf: bytes)
            }
        }
        return out
    }

    private func pad(_ b: [UInt8]) -> [UInt8] {
        let p = 16 - (b.count % 16)
        return b + [UInt8](repeating: UInt8(p), count: p)
    }

    func headers(
        query: String,
        body: [UInt8]?,
        deviceId: String,
        now: Int64 = Int64(Date().timeIntervalSince1970 * 1000),
        nonce: [UInt8]? = nil
    ) -> [String: String] {
        let n = nonce ?? (0..<11).map { _ in UInt8.random(in: 0...255) }
        precondition(n.count == 11)
        let ts = now / 1000
        let qMd5 = Array(ByteUtils.md5(Array(query.utf8)).prefix(4))
        let bMd5 = body.map { Array(ByteUtils.md5($0).prefix(4)) } ?? [0, 0, 0, 0]
        var input = qMd5 + bMd5 + [0, 0, 0, 0] + ByteUtils.hex("00060b1c") + ByteUtils.be32(Int32(truncatingIfNeeded: ts))
        let key = ByteUtils.hex("44b9b9d9a4aef9fca493aa757ca3c2c4a496938f")
        for i in 0..<input.count { input[i] ^= key[i] }
        for i in 0..<input.count {
            let v = input[i]
            let swapped = (v << 4) | (v >> 4)
            let next = input[(i + 1) % input.count]
            input[i] = ByteUtils.reverseBits8(swapped ^ next) ^ 0xeb
        }
        var out: [String: String] = [
            "X-Gorgon": ByteUtils.hexString(ByteUtils.hex("8404401c0000") + input),
            "X-Khronos": String(ts),
            "X-SS-Req-Ticket": String(now),
            "X-Argus": argus(query: query, body: body, deviceId: deviceId, ts: ts, nonce: n),
            "X-Ladon": ladon(ts: ts, salt: Array(n[2..<6]), suffix: "8662"),
        ]
        if let b = body {
            out["X-SS-STUB"] = ByteUtils.hexString(ByteUtils.md5(b), uppercase: true)
        }
        return out
    }

    func commentHeaders(
        query: String,
        now: Int64 = Int64(Date().timeIntervalSince1970 * 1000),
        nonce: [UInt8]? = nil
    ) -> [String: String] {
        let n = nonce ?? (0..<11).map { _ in UInt8.random(in: 0...255) }
        precondition(n.count == 11)
        let ts = now / 1000
        let first = ((Int(n[0]) % 7) + 1) << 5
        let second = 0xe0 | (Int(n[1]) & 15)
        var input = Array(ByteUtils.md5(Array(query.utf8)).prefix(4)) +
            [UInt8](repeating: 0, count: 8) +
            ByteUtils.hex("00010704") +
            ByteUtils.be32(Int32(truncatingIfNeeded: ts))
        let key = [0x4a, 0, 0x16, second, 0x47, 0x6c, 0, first]
        var box = Array(0..<256)
        var j = 0
        for i in 0..<256 {
            j = (j + box[i] + key[i % 8]) & 255
            box[i] = box[j]
        }
        j = 0
        for idx in 0..<input.count {
            let i = idx + 1
            j = (j + box[i]) & 255
            box[i] = box[j]
            input[idx] ^= UInt8(box[(box[i] + box[j]) & 255] & 255)
        }
        for i in 0..<input.count {
            let v = input[i]
            let swapped = (v << 4) | (v >> 4)
            let next = input[(i + 1) % input.count]
            input[i] = ByteUtils.reverseBits8(swapped ^ next) ^ 0xeb
        }
        let prefix: [UInt8] = [0x84, 4, UInt8(first & 255), UInt8(second & 255), 0, 0]
        return [
            "X-Gorgon": ByteUtils.hexString(prefix + input),
            "X-Khronos": String(ts),
            "X-SS-Req-Ticket": String(now),
            "X-SS-STUB": "",
            "X-Argus": commentArgus(query: query, ts: ts, nonce: n),
            "X-Ladon": ladon(ts: ts, salt: Array(n[2..<6]), suffix: "3019"),
        ]
    }

    private func ladon(ts: Int64, salt: [UInt8], suffix: String) -> String {
        let ascii = Array(ByteUtils.hexString(ByteUtils.md5(salt + Array("8662".utf8))).utf8)
        var queue: [UInt64] = [
            ByteUtils.u64(ascii, at: 16, little: true),
            ByteUtils.u64(ascii, at: 24, little: true),
        ]
        var head = 0
        var left = ByteUtils.u64(ascii, at: 0, little: true)
        var right = ByteUtils.u64(ascii, at: 8, little: true)
        var keys = [UInt64](repeating: 0, count: 34)
        for i in 0..<34 {
            keys[i] = left
            let next = (ByteUtils.ror64(right, 8) &+ left) ^ UInt64(i)
            queue.append(next)
            left = next ^ ByteUtils.rol64(left, 3)
            right = queue[head]
            head += 1
        }
        let data = pad(Array("\(ts)-1611921764-\(suffix)".utf8))
        var result = salt
        for at in stride(from: 0, to: data.count, by: 16) {
            var a = ByteUtils.u64(data, at: at, little: true)
            var b = ByteUtils.u64(data, at: at + 8, little: true)
            for k in keys {
                b = k ^ (a &+ ByteUtils.ror64(b, 8))
                a = b ^ ByteUtils.rol64(a, 3)
            }
            result.append(contentsOf: ByteUtils.le64(a))
            result.append(contentsOf: ByteUtils.le64(b))
        }
        return ByteUtils.encodeBase64(result)
    }

    private func argus(query: String, body: [UInt8]?, deviceId: String, ts: Int64, nonce: [UInt8]) -> String {
        let randVal = Int64(ByteUtils.u32(nonce, at: 6, little: true) & 0x7fffffff)
        let nested = proto([(1, 1), (2, 1), (3, 1), (7, UInt64(3348294860))])
        let environment = proto([(1, "25053RT47C"), (2, "16"), (3, "update_64"), (4, UInt64(2147483648))])
        let bodyDigest = body.map { ByteUtils.md5($0) } ?? [UInt8](repeating: 0, count: 16)
        let message = proto([
            (1, 0x40401252), (2, 2), (3, randVal), (4, "8662"), (5, deviceId),
            (6, "1611921764"), (7, "7.3.5.32"), (8, "v04.07.01-ml-android"), (9, 135135744),
            (10, [UInt8](repeating: 0, count: 8)), (11, 0), (12, ts * 2),
            (13, Array(ByteUtils.sm3(bodyDigest).prefix(6))),
            (14, Array(ByteUtils.sm3(Array(query.utf8)).prefix(6))),
            (15, nested), (16, [UInt8]()),
            (20, "none"), (21, 738), (23, environment), (25, 2),
        ])
        return wrapArgus(message: message)
    }

    private func commentArgus(query: String, ts: Int64, nonce: [UInt8]) -> String {
        let randVal = UInt64(ByteUtils.u32(nonce, at: 6, little: true))
        let nested = proto([
            (1, 2 + (Int(nonce[10]) % 49) * 2),
            (2, 1388734),
            (3, 1388734),
            (4, 1388734),
        ])
        let message = proto([
            (1, 0x40401252), (2, 2), (3, randVal), (4, "3019"),
            (6, "1611921764"), (7, "6.8.1.32"), (8, "v04.07.01-ml-android"), (9, 135135744),
            (10, [UInt8](repeating: 0, count: 8)), (12, ts * 2),
            (13, Array(ByteUtils.sm3([UInt8](repeating: 0, count: 16)).prefix(6))),
            (14, Array(ByteUtils.sm3(Array(query.utf8)).prefix(6))),
            (15, nested), (20, "none"), (21, 738),
        ])
        return wrapArgus(message: message)
    }

    private func wrapArgus(message: [UInt8]) -> String {
        let secret = ByteUtils.hex("ac1adaae95a7af94a5114ab3b3a97dd80050aa0a39314c40528caec95256c28c")
        let derived = ByteUtils.sm3(secret + ByteUtils.hex("3ccc567b") + secret)
        var keys = [UInt64](repeating: 0, count: 72)
        for i in 0..<4 { keys[i] = ByteUtils.u64(derived, at: i * 8, little: true) }
        for i in 4..<72 {
            let x = ByteUtils.ror64(keys[i - 1], 3) ^ keys[i - 3]
            let zBit = (UInt64(0x3dc94c3a046d678b) >> UInt64((i - 4) % 62)) & 1
            keys[i] = (~keys[i - 4]) ^ x ^ ByteUtils.ror64(x, 1) ^ zBit ^ 3
        }
        let blocks = pad(message)
        var encrypted = [UInt8]()
        encrypted.reserveCapacity(blocks.count)
        for at in stride(from: 0, to: blocks.count, by: 16) {
            var a = ByteUtils.u64(blocks, at: at, little: true)
            var b = ByteUtils.u64(blocks, at: at + 8, little: true)
            for k in keys {
                let next = a ^ (ByteUtils.rol64(b, 1) & ByteUtils.rol64(b, 8)) ^ ByteUtils.rol64(b, 2) ^ k
                a = b
                b = next
            }
            encrypted.append(contentsOf: ByteUtils.le64(a))
            encrypted.append(contentsOf: ByteUtils.le64(b))
        }
        let mask = ByteUtils.hex("d04ffdffd04ffdff")
        var scrambled = [UInt8](repeating: 0, count: encrypted.count)
        for i in 0..<encrypted.count { scrambled[i] = encrypted[i] ^ mask[i % 8] }
        let container = ByteUtils.hex("a6e783ee7001100918") + Array((mask + scrambled).reversed()) + ByteUtils.hex("567b")
        let enc = ByteUtils.aesCBC(
            encrypt: true,
            pkcs7: true,
            key: ByteUtils.md5(Array(secret[0..<16])),
            iv: ByteUtils.md5(Array(secret[16..<32])),
            data: container
        )
        return ByteUtils.encodeBase64(ByteUtils.hex("3ccc") + enc)
    }
}

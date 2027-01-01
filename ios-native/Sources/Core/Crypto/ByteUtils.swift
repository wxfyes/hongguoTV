// SPDX-License-Identifier: GPL-3.0-only
import CommonCrypto
import CryptoKit
import Foundation
import zlib

enum ByteUtils {
    static func hex(_ value: String) -> [UInt8] {
        let chars = Array(value.utf8)
        precondition(chars.count % 2 == 0, "Hex string must have even length")
        var out = [UInt8]()
        out.reserveCapacity(chars.count / 2)
        var i = 0
        while i < chars.count {
            let hi = nibble(chars[i])
            let lo = nibble(chars[i + 1])
            out.append((hi << 4) | lo)
            i += 2
        }
        return out
    }

    private static func nibble(_ c: UInt8) -> UInt8 {
        switch c {
        case 48...57: return c - 48
        case 65...70: return c - 55
        case 97...102: return c - 87
        default: return 0
        }
    }

    static func hexString(_ bytes: [UInt8], uppercase: Bool = false) -> String {
        let table: [UInt8] = uppercase
            ? Array("0123456789ABCDEF".utf8)
            : Array("0123456789abcdef".utf8)
        var out = [UInt8]()
        out.reserveCapacity(bytes.count * 2)
        for b in bytes {
            out.append(table[Int(b >> 4)])
            out.append(table[Int(b & 0x0f)])
        }
        return String(decoding: out, as: UTF8.self)
    }

    static func decodeBase64(_ s: String) -> [UInt8]? {
        var normalized = s
            .replacingOccurrences(of: "-", with: "+")
            .replacingOccurrences(of: "_", with: "/")
            .trimmingCharacters(in: .whitespacesAndNewlines)
        let rem = normalized.count % 4
        if rem == 1 { return nil }
        if rem > 0 { normalized += String(repeating: "=", count: 4 - rem) }
        guard let data = Data(base64Encoded: normalized, options: .ignoreUnknownCharacters) else {
            return nil
        }
        return [UInt8](data)
    }

    static func encodeBase64(_ bytes: [UInt8]) -> String {
        Data(bytes).base64EncodedString()
    }

    static func le32(_ n: Int32) -> [UInt8] {
        let v = UInt32(bitPattern: n)
        return [
            UInt8(v & 0xff),
            UInt8((v >> 8) & 0xff),
            UInt8((v >> 16) & 0xff),
            UInt8((v >> 24) & 0xff),
        ]
    }

    static func be32(_ n: Int32) -> [UInt8] {
        let v = UInt32(bitPattern: n)
        return [
            UInt8((v >> 24) & 0xff),
            UInt8((v >> 16) & 0xff),
            UInt8((v >> 8) & 0xff),
            UInt8(v & 0xff),
        ]
    }

    static func le64(_ n: UInt64) -> [UInt8] {
        [
            UInt8(n & 0xff),
            UInt8((n >> 8) & 0xff),
            UInt8((n >> 16) & 0xff),
            UInt8((n >> 24) & 0xff),
            UInt8((n >> 32) & 0xff),
            UInt8((n >> 40) & 0xff),
            UInt8((n >> 48) & 0xff),
            UInt8((n >> 56) & 0xff),
        ]
    }

    static func i32(_ data: [UInt8], at: Int, little: Bool = false) -> Int32 {
        let b0 = UInt32(data[at])
        let b1 = UInt32(data[at + 1])
        let b2 = UInt32(data[at + 2])
        let b3 = UInt32(data[at + 3])
        let v: UInt32 = little
            ? (b0 | (b1 << 8) | (b2 << 16) | (b3 << 24))
            : ((b0 << 24) | (b1 << 16) | (b2 << 8) | b3)
        return Int32(bitPattern: v)
    }

    static func u32(_ data: [UInt8], at: Int, little: Bool = false) -> UInt32 {
        UInt32(bitPattern: i32(data, at: at, little: little))
    }

    static func u64(_ data: [UInt8], at: Int, little: Bool = false) -> UInt64 {
        if little {
            var v: UInt64 = 0
            for i in 0..<8 { v |= UInt64(data[at + i]) << (UInt64(i) * 8) }
            return v
        } else {
            var v: UInt64 = 0
            for i in 0..<8 { v = (v << 8) | UInt64(data[at + i]) }
            return v
        }
    }

    static func i64(_ data: [UInt8], at: Int, little: Bool = false) -> Int64 {
        Int64(bitPattern: u64(data, at: at, little: little))
    }

    static func md5(_ bytes: [UInt8]) -> [UInt8] {
        Array(Insecure.MD5.hash(data: Data(bytes)))
    }

    static func sha512(_ bytes: [UInt8]) -> [UInt8] {
        Array(SHA512.hash(data: Data(bytes)))
    }

    /// GB/T 32905-2016 SM3 256-bit cryptographic hash (matches BouncyCastle SM3Digest byte-for-byte).
    static func sm3(_ input: [UInt8]) -> [UInt8] {
        var msg = input
        let bitLen = UInt64(input.count) &* 8
        msg.append(0x80)
        while (msg.count % 64) != 56 { msg.append(0x00) }
        for shift in stride(from: 56, through: 0, by: -8) {
            msg.append(UInt8((bitLen >> UInt64(shift)) & 0xff))
        }

        var v: [UInt32] = [
            0x7380166f, 0x4914b2b9, 0x172442d7, 0xda8a0600,
            0xa96f30bc, 0x163138aa, 0xe38dee4d, 0xb0fb0e4e,
        ]
        var w = [UInt32](repeating: 0, count: 68)
        var w1 = [UInt32](repeating: 0, count: 64)

        @inline(__always) func rotl(_ x: UInt32, _ n: UInt32) -> UInt32 {
            let k = n & 31
            return k == 0 ? x : ((x << k) | (x >> (32 - k)))
        }
        @inline(__always) func p0(_ x: UInt32) -> UInt32 { x ^ rotl(x, 9) ^ rotl(x, 17) }
        @inline(__always) func p1(_ x: UInt32) -> UInt32 { x ^ rotl(x, 15) ^ rotl(x, 23) }

        var offset = 0
        while offset < msg.count {
            for j in 0..<16 {
                let idx = offset + j * 4
                w[j] = (UInt32(msg[idx]) << 24) |
                    (UInt32(msg[idx + 1]) << 16) |
                    (UInt32(msg[idx + 2]) << 8) |
                    UInt32(msg[idx + 3])
            }
            for j in 16..<68 {
                let tmp = w[j - 16] ^ w[j - 9] ^ rotl(w[j - 3], 15)
                w[j] = p1(tmp) ^ rotl(w[j - 13], 7) ^ w[j - 6]
            }
            for j in 0..<64 { w1[j] = w[j] ^ w[j + 4] }

            var a = v[0], b = v[1], c = v[2], d = v[3]
            var e = v[4], f = v[5], g = v[6], h = v[7]

            for j in 0..<64 {
                let tj: UInt32 = j < 16 ? 0x79cc4519 : 0x7a879d8a
                let ss1 = rotl(rotl(a, 12) &+ e &+ rotl(tj, UInt32(j)), 7)
                let ss2 = ss1 ^ rotl(a, 12)
                let ff: UInt32 = j < 16 ? (a ^ b ^ c) : ((a & b) | (a & c) | (b & c))
                let gg: UInt32 = j < 16 ? (e ^ f ^ g) : ((e & f) | ((~e) & g))
                let tt1 = ff &+ d &+ ss2 &+ w1[j]
                let tt2 = gg &+ h &+ ss1 &+ w[j]
                d = c
                c = rotl(b, 9)
                b = a
                a = tt1
                h = g
                g = rotl(f, 19)
                f = e
                e = p0(tt2)
            }
            v[0] ^= a; v[1] ^= b; v[2] ^= c; v[3] ^= d
            v[4] ^= e; v[5] ^= f; v[6] ^= g; v[7] ^= h
            offset += 64
        }

        var out = [UInt8]()
        out.reserveCapacity(32)
        for word in v {
            out.append(UInt8((word >> 24) & 0xff))
            out.append(UInt8((word >> 16) & 0xff))
            out.append(UInt8((word >> 8) & 0xff))
            out.append(UInt8(word & 0xff))
        }
        return out
    }

    static func xor(_ a: [UInt8], _ b: [UInt8]) -> [UInt8] {
        var out = [UInt8](repeating: 0, count: a.count)
        let n = b.count
        for i in 0..<a.count { out[i] = a[i] ^ b[i % n] }
        return out
    }

    @inline(__always)
    static func rol32(_ v: Int32, _ n: Int32) -> Int32 {
        let u = UInt32(bitPattern: v)
        let k = UInt32(bitPattern: n) & 31
        return Int32(bitPattern: k == 0 ? u : ((u << k) | (u >> (32 - k))))
    }

    @inline(__always)
    static func ror32(_ v: Int32, _ n: Int32) -> Int32 {
        let u = UInt32(bitPattern: v)
        let k = UInt32(bitPattern: n) & 31
        return Int32(bitPattern: k == 0 ? u : ((u >> k) | (u << (32 - k))))
    }

    @inline(__always)
    static func rol64(_ v: UInt64, _ n: UInt64) -> UInt64 {
        let k = n & 63
        return k == 0 ? v : ((v << k) | (v >> (64 - k)))
    }

    @inline(__always)
    static func ror64(_ v: UInt64, _ n: UInt64) -> UInt64 {
        let k = n & 63
        return k == 0 ? v : ((v >> k) | (v << (64 - k)))
    }

    /// Reverses the bit order of an 8-bit byte (equals Kotlin `Integer.reverse(x) ushr 24`).
    @inline(__always)
    static func reverseBits8(_ x: UInt8) -> UInt8 {
        var b = x
        b = ((b & 0xF0) >> 4) | ((b & 0x0F) << 4)
        b = ((b & 0xCC) >> 2) | ((b & 0x33) << 2)
        b = ((b & 0xAA) >> 1) | ((b & 0x55) << 1)
        return b
    }

    static func aesCBC(encrypt: Bool, pkcs7: Bool, key: [UInt8], iv: [UInt8], data: [UInt8]) -> [UInt8] {
        let op = CCOperation(encrypt ? kCCEncrypt : kCCDecrypt)
        let opts = CCOptions(pkcs7 ? kCCOptionPKCS7Padding : 0)
        var outBuf = [UInt8](repeating: 0, count: data.count + kCCBlockSizeAES128)
        var outLen = 0
        let status = CCCrypt(
            op,
            CCAlgorithm(kCCAlgorithmAES),
            opts,
            key, key.count,
            iv,
            data, data.count,
            &outBuf, outBuf.count,
            &outLen
        )
        guard status == kCCSuccess else { return [] }
        return Array(outBuf.prefix(outLen))
    }

    static func aesCTR(key: [UInt8], iv: [UInt8], data: [UInt8]) -> [UInt8] {
        if data.isEmpty { return [] }
        var cryptor: CCCryptorRef?
        let createStatus = CCCryptorCreateWithMode(
            CCOperation(kCCDecrypt),
            CCMode(kCCModeCTR),
            CCAlgorithm(kCCAlgorithmAES),
            CCPadding(ccNoPadding),
            iv,
            key, key.count,
            nil, 0, 0,
            CCModeOptions(kCCModeOptionCTR_BE),
            &cryptor
        )
        guard createStatus == kCCSuccess, let ref = cryptor else { return [] }
        defer { CCCryptorRelease(ref) }
        var outBuf = [UInt8](repeating: 0, count: data.count)
        var moved = 0
        let status = CCCryptorUpdate(ref, data, data.count, &outBuf, outBuf.count, &moved)
        guard status == kCCSuccess else { return [] }
        return Array(outBuf.prefix(moved))
    }

    static func gzip(_ input: [UInt8]) -> [UInt8] {
        if input.isEmpty { return [] }
        var stream = z_stream()
        let initStatus = deflateInit2_(
            &stream,
            Z_DEFAULT_COMPRESSION,
            Z_DEFLATED,
            MAX_WBITS + 16,
            MAX_MEM_LEVEL,
            Z_DEFAULT_STRATEGY,
            ZLIB_VERSION,
            Int32(MemoryLayout<z_stream>.size)
        )
        guard initStatus == Z_OK else { return [] }
        defer { deflateEnd(&stream) }

        var output = [UInt8]()
        let chunkSize = 16384
        var chunk = [UInt8](repeating: 0, count: chunkSize)

        input.withUnsafeBytes { rawIn in
            guard let inPtr = rawIn.bindMemory(to: Bytef.self).baseAddress else { return }
            stream.next_in = UnsafeMutablePointer(mutating: inPtr)
            stream.avail_in = uInt(input.count)
            repeat {
                let produced: Int = chunk.withUnsafeMutableBytes { rawOut in
                    guard let outPtr = rawOut.bindMemory(to: Bytef.self).baseAddress else { return 0 }
                    stream.next_out = outPtr
                    stream.avail_out = uInt(chunkSize)
                    deflate(&stream, Z_FINISH)
                    return chunkSize - Int(stream.avail_out)
                }
                if produced > 0 { output.append(contentsOf: chunk[0..<produced]) }
            } while stream.avail_out == 0
        }
        return output
    }
}

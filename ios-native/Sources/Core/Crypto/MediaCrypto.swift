// SPDX-License-Identifier: GPL-3.0-only
// Port of MediaCrypto.kt (spade_a key derivation, encrypted URL decryption, CENC MP4 moov parser & AES-CTR range decryptor)
import Foundation

enum MediaCryptoError: LocalizedError {
    case message(String)
    var errorDescription: String? {
        switch self { case .message(let m): return m }
    }
}

enum MediaCrypto {
    struct Sample {
        let start: Int64
        let end: Int64
        let iv: [UInt8]
        let encryptedOffset: Int64
    }

    struct Prepared {
        let header: [UInt8]
        let samples: [Sample]
    }

    struct Box {
        let start: Int
        let end: Int
        let body: Int
        let type: String
    }

    static func deriveKey(_ value: String) throws -> [UInt8] {
        guard let raw = ByteUtils.decodeBase64(value), raw.count >= 3 else {
            throw MediaCryptoError.message("内容密钥格式异常")
        }
        let xorHead = Int(raw[0] ^ raw[1] ^ raw[2])
        let length = min(raw.count - xorHead + 47, raw.count - 1)
        guard length >= 33 else { throw MediaCryptoError.message("内容密钥长度异常") }
        var work = Array(raw[1..<(1 + length)])
        var a = 85
        var b = 246
        for i in 0..<work.count {
            let old = Int(work[i])
            let prev = (i & 1) != 0 ? a : b
            if (i & 1) != 0 { a = old } else { b = old }
            let val = (-21 - i.nonzeroBitCount + (prev ^ old)) & 255
            work[i] = UInt8(val)
        }
        let hexStr = String(bytes: work[1..<33], encoding: .ascii) ?? ""
        guard hexStr.count == 32 else { throw MediaCryptoError.message("内容密钥解码异常") }
        let key = ByteUtils.hex(hexStr)
        guard key.count == 16 else { throw MediaCryptoError.message("内容密钥字节数异常") }
        return key
    }

    static func decryptUrl(_ value: String, seed: [UInt8]) throws -> String {
        guard let raw = ByteUtils.decodeBase64(value),
              raw.count >= 20, raw[0] == 0xa8, raw[2] == 1, raw[3] == 0
        else {
            throw MediaCryptoError.message("播放地址加密格式异常")
        }
        let constants = ByteUtils.hex(
            "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58"
        )
        let h = ByteUtils.sha512(ByteUtils.sha512(seed) + constants)
        let cipherLen = ((raw.count - 4) / 16) * 16
        let bytes = ByteUtils.aesCBC(
            encrypt: false,
            pkcs7: false,
            key: Array(h[0..<16]),
            iv: Array(h[16..<32]),
            data: Array(raw[4..<(4 + cipherLen)])
        )
        guard !bytes.isEmpty else { throw MediaCryptoError.message("播放地址解密为空") }
        var end = bytes.count
        let padding = Int(bytes[bytes.count - 1])
        if padding >= 1 && padding <= 16 && padding <= end { end -= padding }
        while end > 0 && bytes[end - 1] == 0 { end -= 1 }
        return String(bytes: bytes[0..<end], encoding: .utf8) ?? ""
    }

    static func box(_ data: [UInt8], at: Int, limit: Int? = nil) -> Box? {
        let lim = limit ?? data.count
        if at < 0 || at + 8 > lim { return nil }
        var size = Int64(ByteUtils.u32(data, at: at))
        var header = 8
        if size == 1 {
            if at + 16 > lim { return nil }
            size = ByteUtils.i64(data, at: at + 8)
            header = 16
        }
        if size == 0 { size = Int64(lim - at) }
        if size < Int64(header) || size > Int64(lim - at) { return nil }
        let type = String(bytes: data[(at + 4)..<(at + 8)], encoding: .ascii) ?? ""
        return Box(start: at, end: at + Int(size), body: at + header, type: type)
    }

    static func find(_ data: [UInt8], type: String, start: Int, limit: Int) -> Box? {
        guard limit - 8 >= start, let firstByte = type.utf8.first else { return nil }
        for at in start...(limit - 8) {
            if data[at + 4] == firstByte {
                if let b = box(data, at: at, limit: limit), b.type == type { return b }
            }
        }
        return nil
    }

    static func headerEnd(_ first: [UInt8], total: Int64) throws -> Int {
        guard first.count >= 16,
              String(bytes: first[4..<8], encoding: .ascii) == "ftyp"
        else { throw MediaCryptoError.message("不支持的视频容器") }
        let ftyp = Int64(ByteUtils.u32(first, at: 0))
        guard ftyp >= 8,
              ftyp + 8 <= Int64(first.count),
              String(bytes: first[(Int(ftyp) + 4)..<(Int(ftyp) + 8)], encoding: .ascii) == "moov"
        else { throw MediaCryptoError.message("视频索引不在文件开头") }
        let size = Int64(ByteUtils.u32(first, at: Int(ftyp)))
        let end = ftyp + size
        guard size >= 8, end <= total, end <= 8 * 1024 * 1024 else {
            throw MediaCryptoError.message("视频索引大小异常")
        }
        return Int(end)
    }

    static func prepare(_ data: [UInt8], key: [UInt8]?) throws -> Prepared {
        guard key != nil else { return Prepared(header: data, samples: []) }
        let ftypSize = Int(ByteUtils.u32(data, at: 0))
        guard let moov = box(data, at: ftypSize), moov.type == "moov" else {
            throw MediaCryptoError.message("视频索引不完整")
        }
        var samples = [Sample]()
        var header = data
        var cursor = moov.body

        func readCount(_ at: Int, _ limit: Int) throws -> Int {
            guard at + 4 <= limit else { throw MediaCryptoError.message("索引越界") }
            let c = ByteUtils.u32(data, at: at)
            guard c <= 200_000 else { throw MediaCryptoError.message("索引数量过大") }
            return Int(c)
        }

        while cursor < moov.end {
            guard let track = box(data, at: cursor, limit: moov.end) else {
                throw MediaCryptoError.message("视频轨道格式异常")
            }
            cursor = track.end
            if track.type != "trak" { continue }
            guard let stbl = find(data, type: "stbl", start: track.body, limit: track.end),
                  let saiz = find(data, type: "saiz", start: stbl.body, limit: stbl.end)
            else { continue }
            guard let saio = find(data, type: "saio", start: stbl.body, limit: stbl.end) else {
                throw MediaCryptoError.message("视频加密索引缺失")
            }
            guard let stsz = find(data, type: "stsz", start: stbl.body, limit: stbl.end) else {
                throw MediaCryptoError.message("样本索引缺失")
            }
            guard let stsc = find(data, type: "stsc", start: stbl.body, limit: stbl.end) else {
                throw MediaCryptoError.message("块索引缺失")
            }
            guard let chunks = find(data, type: "stco", start: stbl.body, limit: stbl.end)
                ?? find(data, type: "co64", start: stbl.body, limit: stbl.end)
            else { throw MediaCryptoError.message("块偏移缺失") }

            let n = try readCount(stsz.body + 8, stsz.end)
            let defaultSize = Int64(ByteUtils.u32(data, at: stsz.body + 4))
            if defaultSize == 0 && stsz.body + 12 + n * 4 > stsz.end {
                throw MediaCryptoError.message("样本索引截断")
            }
            let sizes: [Int64] = (0..<n).map { i in
                defaultSize > 0 ? defaultSize : Int64(ByteUtils.u32(data, at: stsz.body + 12 + i * 4))
            }

            let chunkCount = try readCount(chunks.body + 4, chunks.end)
            let width = chunks.type == "co64" ? 8 : 4
            if chunks.body + 8 + chunkCount * width > chunks.end {
                throw MediaCryptoError.message("块偏移截断")
            }
            let offsets: [Int64] = (0..<chunkCount).map { i in
                width == 8
                    ? ByteUtils.i64(data, at: chunks.body + 8 + i * 8)
                    : Int64(ByteUtils.u32(data, at: chunks.body + 8 + i * 4))
            }

            let entryCount = try readCount(stsc.body + 4, stsc.end)
            if stsc.body + 8 + entryCount * 12 > stsc.end || entryCount == 0 {
                throw MediaCryptoError.message("块索引截断")
            }
            let entries: [(Int64, Int64)] = (0..<entryCount).map { i in
                (
                    Int64(ByteUtils.u32(data, at: stsc.body + 8 + i * 12)),
                    Int64(ByteUtils.u32(data, at: stsc.body + 12 + i * 12))
                )
            }

            let sizeBase = saiz.body + 4 + ((ByteUtils.i32(data, at: saiz.body) & 1) != 0 ? 8 : 0)
            if sizeBase + 5 > saiz.end { throw MediaCryptoError.message("辅助索引截断") }
            let auxDefault = Int(data[sizeBase])
            let auxCount = try readCount(sizeBase + 1, saiz.end)
            if auxCount != n || (auxDefault == 0 && sizeBase + 5 + n > saiz.end) {
                throw MediaCryptoError.message("辅助索引数量不一致")
            }
            let auxSizes: [Int] = (0..<n).map { i in
                auxDefault > 0 ? auxDefault : Int(data[sizeBase + 5 + i])
            }

            let offsetBase = saio.body + 4 + ((ByteUtils.i32(data, at: saio.body) & 1) != 0 ? 8 : 0)
            let offsetWidth = data[saio.body] == 1 ? 8 : 4
            if (try readCount(offsetBase, saio.end)) != 1 || offsetBase + 4 + offsetWidth > saio.end {
                throw MediaCryptoError.message("不支持的辅助索引布局")
            }
            var aux: Int64 = offsetWidth == 8
                ? ByteUtils.i64(data, at: offsetBase + 4)
                : Int64(ByteUtils.u32(data, at: offsetBase + 4))
            let auxEnd = aux + auxSizes.reduce(Int64(0)) { $0 + Int64($1) }
            if aux < 0 || auxEnd > Int64(data.count) {
                throw MediaCryptoError.message("辅助数据超出索引范围")
            }

            var sampleIndex = 0
            var entry = 0
            for chunk in 0..<offsets.count {
                while entry + 1 < entries.count && entries[entry + 1].0 <= Int64(chunk + 1) {
                    entry += 1
                }
                let count = Int(entries[entry].1)
                if count > n - sampleIndex || entries[entry].0 > Int64(chunk + 1) {
                    throw MediaCryptoError.message("样本与块数量不一致")
                }
                var position = offsets[chunk]
                for _ in 0..<count {
                    let length = sizes[sampleIndex]
                    let auxSize = auxSizes[sampleIndex]
                    if position < 0 || length <= 0 || position > Int64.max - length || auxSize < 8 {
                        throw MediaCryptoError.message("样本索引异常")
                    }
                    let auxInt = Int(aux)
                    let iv = Array(data[auxInt..<(auxInt + 8)]) + [UInt8](repeating: 0, count: 8)
                    if auxSize == 8 {
                        samples.append(Sample(start: position, end: position + length, iv: iv, encryptedOffset: 0))
                    } else {
                        if auxSize < 10 { throw MediaCryptoError.message("不支持的加密样本格式") }
                        let subs = (Int(data[auxInt + 8]) << 8) | Int(data[auxInt + 9])
                        if auxSize != 10 + subs * 6 { throw MediaCryptoError.message("加密子样本索引异常") }
                        var offset = position
                        var encrypted: Int64 = 0
                        for sub in 0..<subs {
                            let at = auxInt + 10 + sub * 6
                            let clear = Int64((Int(data[at]) << 8) | Int(data[at + 1]))
                            let size = Int64(ByteUtils.u32(data, at: at + 2))
                            offset += clear
                            if offset + size > position + length {
                                throw MediaCryptoError.message("加密子样本越界")
                            }
                            if size > 0 {
                                samples.append(Sample(start: offset, end: offset + size, iv: iv, encryptedOffset: encrypted))
                            }
                            encrypted += size
                            offset += size
                        }
                        if offset != position + length {
                            throw MediaCryptoError.message("加密子样本长度异常")
                        }
                    }
                    position += length
                    aux += Int64(auxSize)
                    sampleIndex += 1
                }
            }
            if sampleIndex != n { throw MediaCryptoError.message("视频样本不完整") }

            // Replace encv/enca with original frma codec tag and neutralize sinf -> free
            var at = stbl.body
            while at + 8 <= stbl.end {
                guard let sinf = find(data, type: "sinf", start: at, limit: stbl.end) else { break }
                guard let frma = find(data, type: "frma", start: sinf.body, limit: sinf.end),
                      frma.body + 4 <= frma.end
                else { throw MediaCryptoError.message("原始编码格式缺失") }
                let original = Array(data[frma.body..<(frma.body + 4)])
                var entryAt = sinf.start - 1
                while entryAt >= stbl.body {
                    let t = String(bytes: data[entryAt..<(entryAt + 4)], encoding: .ascii)
                    if t == "encv" || t == "enca" {
                        for k in 0..<4 { header[entryAt + k] = original[k] }
                        break
                    }
                    entryAt -= 1
                }
                let freeTag = Array("free".utf8)
                for k in 0..<4 { header[sinf.start + 4 + k] = freeTag[k] }
                for k in sinf.body..<sinf.end { header[k] = 0 }
                at = sinf.end
            }
        }
        guard !samples.isEmpty else { throw MediaCryptoError.message("视频加密索引不可用") }
        let sorted = samples.sorted { $0.start < $1.start }
        for i in 0..<(sorted.count - 1) {
            if sorted[i].end > sorted[i + 1].start {
                throw MediaCryptoError.message("视频样本重叠")
            }
        }
        return Prepared(header: header, samples: sorted)
    }

    /// Adds a 64-bit block increment to a 128-bit big-endian IV with wrap-around (mod 2^128).
    static func addCounter(_ iv: [UInt8], blocks: UInt64) -> [UInt8] {
        var out = iv
        var carry = blocks
        var idx = 15
        while idx >= 0 && carry > 0 {
            let sum = UInt64(out[idx]) + (carry & 0xff)
            out[idx] = UInt8(sum & 0xff)
            carry = (carry >> 8) + (sum >> 8)
            idx -= 1
        }
        return out
    }

    static func decrypt(_ data: [UInt8], start: Int64, key: [UInt8]?, prepared: Prepared) -> [UInt8] {
        precondition(start >= 0)
        var result = data
        let end = start + Int64(data.count)
        let headerLen = Int64(prepared.header.count)
        if start < headerLen {
            let copyEnd = Int(min(end, headerLen))
            let copyStart = Int(start)
            for i in copyStart..<copyEnd {
                result[i - copyStart] = prepared.header[i]
            }
        }
        guard let key = key else { return result }
        let samples = prepared.samples
        var low = 0
        var high = samples.count
        while low < high {
            let mid = (low + high) >> 1
            if samples[mid].end <= start { low = mid + 1 } else { high = mid }
        }
        for i in low..<samples.count {
            let sample = samples[i]
            if sample.start >= end { break }
            let begin = max(start, sample.start)
            let stop = min(end, sample.end)
            if begin >= stop { continue }
            let relative = UInt64(begin - sample.start + sample.encryptedOffset)
            let skip = Int(relative % 16)
            let iv = addCounter(sample.iv, blocks: relative / 16)
            let dstBegin = Int(begin - start)
            let dstStop = Int(stop - start)
            let input = [UInt8](repeating: 0, count: skip) + Array(result[dstBegin..<dstStop])
            let decrypted = ByteUtils.aesCTR(key: key, iv: iv, data: input)
            if decrypted.count >= skip + (dstStop - dstBegin) {
                for j in 0..<(dstStop - dstBegin) {
                    result[dstBegin + j] = decrypted[skip + j]
                }
            }
        }
        return result
    }
}

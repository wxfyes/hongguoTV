// SPDX-License-Identifier: GPL-3.0-only
import Foundation

/// Protocol-specific transform ported byte-for-byte from Kotlin `AesV3.kt` (v4 & v5).
struct AesV3 {
    private let v5: Bool
    private let box: [Int]
    private let con: [Int]
    private let order: [Int]
    private let keys: [[Int]]

    init(key: [UInt8], timestamp: Int32, v5: Bool = false) {
        self.v5 = v5
        let word = Int(timestamp & 3)
        let fullSbox = v5 ? V5Constants.sbox : VendorConstants.sbox
        self.box = fullSbox[(word * 256)..<((word + 1) * 256)].map { Int($0) }

        if v5 {
            self.con = [
                [2, 0, 3, 1], [1, 3, 2, 0], [3, 2, 1, 0], [2, 3, 1, 0],
            ][word]
            self.order = [
                [0, 9, 14, 15, 4, 13, 2, 7, 8, 1, 6, 3, 12, 5, 10, 11],
                [0, 9, 14, 11, 4, 13, 2, 3, 8, 1, 6, 15, 12, 5, 10, 7],
                [0, 9, 14, 3, 4, 13, 2, 15, 8, 1, 6, 11, 12, 5, 10, 7],
                [0, 9, 14, 15, 4, 13, 2, 3, 8, 1, 6, 11, 12, 5, 10, 7],
            ][word]
        } else {
            self.con = [
                [1, 0, 2, 3], [2, 0, 3, 1], [0, 1, 3, 2], [1, 0, 2, 3],
            ][word]
            self.order = [
                [0, 9, 14, 11, 4, 13, 2, 7, 8, 1, 6, 15, 12, 5, 10, 3],
                [0, 9, 14, 15, 4, 13, 2, 7, 8, 1, 6, 3, 12, 5, 10, 11],
                [0, 9, 14, 7, 4, 13, 2, 11, 8, 1, 6, 3, 12, 5, 10, 15],
                [0, 9, 14, 11, 4, 13, 2, 7, 8, 1, 6, 15, 12, 5, 10, 3],
            ][word]
        }

        let initial: Int32 = v5
            ? [
                Int32(bitPattern: 0xbbb5de72),
                Int32(bitPattern: 0xd4638d5b),
                Int32(bitPattern: 0x92a5f73b),
                Int32(bitPattern: 0x89f8a1c9),
            ][word]
            : [
                Int32(bitPattern: 0xca025ddc),
                Int32(bitPattern: 0x823dc546),
                Int32(bitPattern: 0xc9420583),
                Int32(bitPattern: 0xc298225f),
            ][word]

        let initBytes = ByteUtils.le32(initial)
        let rep = initBytes + initBytes + initBytes + initBytes
        var expanded = ByteUtils.xor(rep, key).map { Int($0) } + [Int](repeating: 0, count: 32)

        var rounds: Int32 = 8
        for i in 4..<12 {
            let at = 4 * (i - 1)
            var a = expanded[at]
            var b = expanded[at + 1]
            var c = expanded[at + 2]
            var d = expanded[at + 3]
            if (i & 3) == 0 {
                let shifted = Int(initial >> (rounds & 24))
                let t = (shifted ^ box[b]) & 255
                b = box[c]
                c = box[d]
                d = box[a]
                a = t
            }
            rounds &+= 2
            expanded[at + 4] = a ^ expanded[at - 12]
            expanded[at + 5] = b ^ expanded[at - 11]
            expanded[at + 6] = c ^ expanded[at - 10]
            expanded[at + 7] = d ^ expanded[at - 9]
        }
        var built = [[Int]]()
        built.reserveCapacity(12)
        for i in 0..<12 {
            built.append(Array(expanded[(i * 4)..<(i * 4 + 4)]))
        }
        self.keys = built
    }

    private func block(_ value: [UInt8]) -> [UInt8] {
        var rows = [[Int]](repeating: [Int](repeating: 0, count: 4), count: 4)
        for i in 0..<4 {
            for j in 0..<4 { rows[i][j] = Int(value[i * 4 + j]) }
        }
        func addCon(_ offset: Int) {
            for i in 0..<4 {
                for j in 0..<4 { rows[i][j] ^= keys[offset + i][con[j]] }
            }
        }
        addCon(0)
        for round in 1...2 {
            for i in 0..<4 {
                for j in 0..<4 { rows[i][j] = box[rows[i][j]] }
            }
            let before = rows
            for i in 0..<4 { rows[i] = before[con[i]] }
            var flat = [Int]()
            flat.reserveCapacity(16)
            for r in rows { flat.append(contentsOf: r) }
            for i in 0..<16 { rows[i / 4][i % 4] = flat[order[i]] }
            if round == 1 {
                for i in 0..<4 {
                    let old = rows[i]
                    rows[i] = (0..<4).map { old[con[$0]] }
                }
                @inline(__always) func xt(_ x: Int) -> Int {
                    ((x << 1) ^ ((x & 128) != 0 ? 0x1b : 0)) & 255
                }
                for i in 0..<4 {
                    let t = rows[0][i] ^ rows[1][i] ^ rows[2][i] ^ rows[3][i]
                    let u = rows[0][i]
                    rows[0][i] = rows[0][i] ^ t ^ xt(rows[0][i] ^ rows[1][i])
                    rows[1][i] = rows[1][i] ^ t ^ xt(rows[1][i] ^ rows[2][i])
                    rows[2][i] = rows[2][i] ^ t ^ xt(rows[2][i] ^ rows[3][i])
                    rows[3][i] = rows[3][i] ^ t ^ xt(rows[3][i] ^ u)
                }
            }
            addCon(round * 4)
        }
        for i in 0..<4 {
            for j in 0..<4 { rows[i][j] ^= keys[4 + i][j] }
        }
        var out = [UInt8]()
        out.reserveCapacity(16)
        for i in 0..<4 {
            for j in 0..<4 { out.append(UInt8(truncatingIfNeeded: rows[i][j])) }
        }
        return out
    }

    func encrypt(_ source: [UInt8], iv: [UInt8]) -> [UInt8] {
        precondition(source.count >= 248)
        var plaintext = [UInt8](repeating: 0, count: 32)
        let wire = v5 ? [6, 5, 3, 4, 2, 7, 1, 0] : [5, 6, 2, 4, 3, 1, 0, 7]
        let compact = v5 ? [1, 7, 3, 6, 2, 0, 4, 5] : [1, 6, 0, 7, 2, 4, 5, 3]
        for i in 0..<31 {
            for j in 0..<8 {
                let bit = (source[i * 8 + j] >> UInt8(wire[j])) & 1
                plaintext[i] |= bit << UInt8(compact[j])
            }
        }
        plaintext[31] = 1
        let first = block(ByteUtils.xor(Array(plaintext[0..<16]), iv))
        let second = block(ByteUtils.xor(Array(plaintext[16..<32]), first))
        let key = first + second
        var out = source
        for i in 0..<31 {
            for j in 0..<8 {
                let at = i * 8 + j
                let mask = ~(UInt8(1) << UInt8(wire[j]))
                let kbit = (key[i] >> UInt8(compact[j])) & 1
                out[at] = (out[at] & mask) | (kbit << UInt8(wire[j]))
            }
        }
        return [key[key.count - 1]] + out
    }
}

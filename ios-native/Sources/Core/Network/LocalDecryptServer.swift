// SPDX-License-Identifier: GPL-3.0-only
// Native 127.0.0.1 HTTP Range decryption & HLS ad-strip proxy for AVPlayer using Apple Network.framework
import Foundation
import Network

final class RemoteVideoSession {
    let info: StreamInfo
    private let session: URLSession
    private(set) var total: Int64 = 0
    private(set) var prepared: MediaCrypto.Prepared?
    private var prefixCache = [UInt8]()

    init(info: StreamInfo, session: URLSession = HongguoAPI.shared.session) {
        self.info = info
        self.session = session
    }

    func open() async throws {
        // Fetch first 256 KiB to probe ftyp + moov
        let first = try await fetchRange(start: 0, end: 256 * 1024 - 1)
        self.total = first.total
        if info.key == nil {
            self.prefixCache = first.bytes
            self.prepared = MediaCrypto.Prepared(header: first.bytes, samples: [])
            return
        }
        let headerEnd = try MediaCrypto.headerEnd(first.bytes, total: first.total)
        let headerBytes: [UInt8]
        if headerEnd <= first.bytes.count {
            headerBytes = first.bytes
        } else {
            let tail = try await fetchRange(start: Int64(first.bytes.count), end: Int64(headerEnd - 1))
            headerBytes = first.bytes + tail.bytes
        }
        let prep = try MediaCrypto.prepare(Array(headerBytes.prefix(headerEnd)), key: info.key)
        self.prefixCache = MediaCrypto.decrypt(headerBytes, start: 0, key: info.key, prepared: prep)
        self.prepared = prep
    }

    func readDecrypted(start: Int64, length: Int) async throws -> [UInt8] {
        guard let prep = prepared else { throw MediaCryptoError.message("视频流未初始化") }
        let safeEnd = min(start + Int64(length) - 1, total - 1)
        guard safeEnd >= start else { return [] }

        if safeEnd < Int64(prefixCache.count) {
            return Array(prefixCache[Int(start)...Int(safeEnd)])
        }

        let fetched = try await fetchRange(start: start, end: safeEnd)
        return MediaCrypto.decrypt(fetched.bytes, start: start, key: info.key, prepared: prep)
    }

    private func fetchRange(start: Int64, end: Int64) async throws -> (bytes: [UInt8], total: Int64) {
        guard let url = URL(string: info.url) else { throw MediaCryptoError.message("视频地址无效") }
        var req = URLRequest(url: url)
        req.setValue(VendorConstants.videoUA, forHTTPHeaderField: "User-Agent")
        req.setValue("https://novel.snssdk.com/", forHTTPHeaderField: "Referer")
        req.setValue("bytes=\(start)-\(end)", forHTTPHeaderField: "Range")
        req.setValue("identity", forHTTPHeaderField: "Accept-Encoding")
        req.timeoutInterval = 20

        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse else { throw MediaCryptoError.message("视频服务器无响应") }
        if http.statusCode == 206 {
            let cr = http.value(forHTTPHeaderField: "Content-Range") ?? ""
            let full = Self.parseTotalFromContentRange(cr) ?? (start + Int64(data.count))
            return ([UInt8](data), full)
        } else if http.statusCode == 200 && start == 0 {
            return ([UInt8](data), Int64(data.count))
        }
        throw MediaCryptoError.message("视频分段读取失败（HTTP \(http.statusCode)）")
    }

    private static func parseTotalFromContentRange(_ header: String) -> Int64? {
        guard let slash = header.lastIndex(of: "/") else { return nil }
        return Int64(header[header.index(after: slash)...].trimmingCharacters(in: .whitespaces))
    }
}

/// Loopback HTTP server serving:
/// 1) `/stream/<token>/video.mp4` -> decrypted Hongguo MP4 (supports Range scrubbing + PiP)
/// 2) `/hls/<token>/index.m3u8`   -> ad-stripped HLS playlist with custom headers & absolute segment URLs
final class LocalDecryptServer {
    static let shared = LocalDecryptServer()

    private struct ProxyTarget {
        let url: String
        let headers: [String: String]
        let stripAds: Bool
    }

    private let queue = DispatchQueue(label: "com.family.hongguoios.localproxy", qos: .userInitiated, attributes: .concurrent)
    private let stateLock = NSLock()
    private var listener: NWListener?
    private(set) var port: UInt16 = 0
    private var videoSlots = [String: RemoteVideoSession]()
    private var videoOrder = [String]()
    private var proxyTargets = [String: ProxyTarget]()
    private var proxyOrder = [String]()

    private lazy var mediaSession: URLSession = {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 18
        cfg.timeoutIntervalForResource = 90
        cfg.httpMaximumConnectionsPerHost = 6
        return URLSession(configuration: cfg)
    }()

    func ensureStarted() throws -> UInt16 {
        stateLock.lock()
        if listener != nil && port > 0 {
            let p = port
            stateLock.unlock()
            return p
        }
        stateLock.unlock()

        let params = NWParameters.tcp
        params.allowLocalEndpointReuse = true
        params.requiredLocalEndpoint = NWEndpoint.hostPort(host: .ipv4(.loopback), port: .any)

        let l = try NWListener(using: params)
        let readySem = DispatchSemaphore(value: 0)
        var startErr: Error?

        l.stateUpdateHandler = { [weak self] state in
            switch state {
            case .ready:
                if let p = l.port?.rawValue {
                    self?.stateLock.lock()
                    self?.port = p
                    self?.stateLock.unlock()
                }
                readySem.signal()
            case .failed(let err):
                startErr = err
                readySem.signal()
            default:
                break
            }
        }
        l.newConnectionHandler = { [weak self] conn in
            self?.handleConnection(conn)
        }
        l.start(queue: queue)
        _ = readySem.wait(timeout: .now() + 3.0)

        if let err = startErr { throw err }
        stateLock.lock()
        self.listener = l
        let boundPort = self.port
        stateLock.unlock()
        guard boundPort > 0 else {
            throw MediaCryptoError.message("本地解密端口启动失败")
        }
        return boundPort
    }

    func mount(_ video: RemoteVideoSession) throws -> URL {
        let p = try ensureStarted()
        let token = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        stateLock.lock()
        videoSlots[token] = video
        videoOrder.append(token)
        while videoOrder.count > 3 {
            let old = videoOrder.removeFirst()
            videoSlots.removeValue(forKey: old)
        }
        stateLock.unlock()
        return URL(string: "http://127.0.0.1:\(p)/stream/\(token)/video.mp4")!
    }

    func unmount() {
        stateLock.lock()
        videoSlots.removeAll()
        videoOrder.removeAll()
        stateLock.unlock()
    }

    /// Mount an external VOD m3u8/stream URL with ad-stripping and optional custom headers.
    func mountProxy(url: String, headers: [String: String] = [:], stripAds: Bool = true) throws -> URL {
        let p = try ensureStarted()
        let token = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        stateLock.lock()
        proxyTargets[token] = ProxyTarget(url: url, headers: headers, stripAds: stripAds)
        proxyOrder.append(token)
        while proxyOrder.count > 12 {
            let old = proxyOrder.removeFirst()
            proxyTargets.removeValue(forKey: old)
        }
        stateLock.unlock()
        return URL(string: "http://127.0.0.1:\(p)/hls/\(token)/index.m3u8")!
    }

    private func handleConnection(_ conn: NWConnection) {
        conn.start(queue: queue)
        readHTTPRequest(conn: conn, buffer: Data()) { [weak self] reqData in
            guard let self = self, let data = reqData, let text = String(data: data, encoding: .utf8) else {
                conn.cancel()
                return
            }
            Task.detached(priority: .userInitiated) {
                await self.respond(conn: conn, rawRequest: text)
            }
        }
    }

    private func readHTTPRequest(conn: NWConnection, buffer: Data, completion: @escaping (Data?) -> Void) {
        conn.receive(minimumIncompleteLength: 1, maximumLength: 8192) { data, _, isComplete, error in
            if error != nil { completion(nil); return }
            var next = buffer
            if let d = data { next.append(d) }
            if next.range(of: Data("\r\n\r\n".utf8)) != nil {
                completion(next)
            } else if isComplete || next.count > 16384 {
                completion(next.isEmpty ? nil : next)
            } else {
                self.readHTTPRequest(conn: conn, buffer: next, completion: completion)
            }
        }
    }

    private func respond(conn: NWConnection, rawRequest: String) async {
        let lines = rawRequest.components(separatedBy: "\r\n")
        guard let firstLine = lines.first else { conn.cancel(); return }
        let parts = firstLine.split(separator: " ")
        guard parts.count >= 2 else { conn.cancel(); return }
        let method = String(parts[0]).uppercased()
        let rawTarget = String(parts[1])
        let pathOnly = rawTarget.split(separator: "?", maxSplits: 1).first.map(String.init) ?? rawTarget
        let queryOnly = rawTarget.contains("?") ? String(rawTarget.split(separator: "?", maxSplits: 1).last ?? "") : ""

        var headers = [String: String]()
        for line in lines.dropFirst() {
            if line.isEmpty { break }
            if let colon = line.firstIndex(of: ":") {
                let k = String(line[..<colon]).trimmingCharacters(in: .whitespaces).lowercased()
                let v = String(line[line.index(after: colon)...]).trimmingCharacters(in: .whitespaces)
                headers[k] = v
            }
        }

        if pathOnly.hasPrefix("/hls/") {
            await handleHlsProxy(conn: conn, method: method, path: pathOnly, query: queryOnly)
            return
        }

        // /stream/<token>/video.mp4
        let segs = pathOnly.split(separator: "/").map(String.init)
        guard segs.count >= 3, segs[0] == "stream" else {
            await sendData(conn, Data("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
            conn.cancel()
            return
        }
        let token = segs[1]
        stateLock.lock()
        let video = videoSlots[token]
        stateLock.unlock()

        guard let video = video else {
            await sendData(conn, Data("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
            conn.cancel()
            return
        }

        let total = video.total
        guard total > 0 else {
            await sendData(conn, Data("HTTP/1.1 503 Service Unavailable\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
            conn.cancel()
            return
        }

        guard let range = Self.parseRange(headers["range"], total: total) else {
            let head = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */\(total)\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            await sendData(conn, Data(head.utf8))
            conn.cancel()
            return
        }

        let contentLength = range.end - range.start + 1
        var respHead = range.partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n"
        respHead += "Content-Type: video/mp4\r\n"
        respHead += "Accept-Ranges: bytes\r\n"
        respHead += "Content-Length: \(contentLength)\r\n"
        if range.partial {
            respHead += "Content-Range: bytes \(range.start)-\(range.end)/\(total)\r\n"
        }
        respHead += "Cache-Control: no-store\r\n"
        respHead += "Connection: close\r\n\r\n"

        guard await sendData(conn, Data(respHead.utf8)) else {
            conn.cancel()
            return
        }
        if method == "HEAD" {
            conn.cancel()
            return
        }

        var cursor = range.start
        var remaining = contentLength
        let chunkMax = 256 * 1024
        while remaining > 0 {
            if case .cancelled = conn.state { break }
            if case .failed = conn.state { break }
            let want = Int(min(remaining, Int64(chunkMax)))
            do {
                let decrypted = try await video.readDecrypted(start: cursor, length: want)
                if decrypted.isEmpty { break }
                guard await sendData(conn, Data(decrypted)) else { break }
                cursor += Int64(decrypted.count)
                remaining -= Int64(decrypted.count)
            } catch {
                break
            }
        }
        conn.cancel()
    }

    private func handleHlsProxy(conn: NWConnection, method: String, path: String, query: String) async {
        let segs = path.split(separator: "/").map(String.init)
        guard segs.count >= 2 else {
            await sendData(conn, Data("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
            conn.cancel()
            return
        }
        let token = segs[1]
        stateLock.lock()
        let target = proxyTargets[token]
        let listenPort = self.port
        stateLock.unlock()

        guard let target = target else {
            await sendData(conn, Data("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
            conn.cancel()
            return
        }

        var upstreamUrl = target.url
        if let uParam = Self.queryParam(query, name: "u"),
           let decoded = ByteUtils.decodeBase64(uParam),
           let s = String(bytes: decoded, encoding: .utf8), !s.isEmpty {
            upstreamUrl = s
        }

        guard let url = URL(string: upstreamUrl) else {
            await sendData(conn, Data("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
            conn.cancel()
            return
        }

        var req = URLRequest(url: url)
        req.httpMethod = method == "HEAD" ? "HEAD" : "GET"
        req.setValue(target.headers["User-Agent"] ?? "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15", forHTTPHeaderField: "User-Agent")
        for (k, v) in target.headers where k.lowercased() != "user-agent" {
            req.setValue(v, forHTTPHeaderField: k)
        }

        do {
            let (data, resp) = try await mediaSession.data(for: req)
            guard let http = resp as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
                await sendData(conn, Data("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
                conn.cancel()
                return
            }
            let finalUrl = resp.url?.absoluteString ?? upstreamUrl
            let rawText = String(data: data, encoding: .utf8) ?? ""
            let outData: Data
            let contentType: String
            if rawText.contains("#EXTM3U") {
                let rewritten = Self.rewriteM3u8(
                    rawText,
                    baseUrl: finalUrl,
                    token: token,
                    port: listenPort,
                    stripAds: target.stripAds
                )
                outData = Data(rewritten.utf8)
                contentType = "application/vnd.apple.mpegurl; charset=utf-8"
            } else {
                outData = data
                contentType = http.value(forHTTPHeaderField: "Content-Type") ?? "application/octet-stream"
            }
            let head = "HTTP/1.1 200 OK\r\nContent-Type: \(contentType)\r\nContent-Length: \(outData.count)\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
            _ = await sendData(conn, Data(head.utf8))
            if method != "HEAD" && !outData.isEmpty {
                _ = await sendData(conn, outData)
            }
        } catch {
            _ = await sendData(conn, Data("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".utf8))
        }
        conn.cancel()
    }

    /// Strip inserted discontinuity ad segments from VOD HLS playlists while preserving master/sub playlist chains.
    static func rewriteM3u8(_ m3u8Text: String, baseUrl: String, token: String, port: UInt16, stripAds: Bool) -> String {
        let lines = m3u8Text.components(separatedBy: .newlines)
        let isMaster = lines.contains { $0.trimmingCharacters(in: .whitespaces).uppercased().hasPrefix("#EXT-X-STREAM-INF") }
        if isMaster {
            return lines.map { raw -> String in
                let t = raw.trimmingCharacters(in: .whitespaces)
                if !t.isEmpty && !t.hasPrefix("#") {
                    let abs = resolveUrl(baseUrl, ref: t)
                    let enc = Data(abs.utf8).base64EncodedString()
                        .replacingOccurrences(of: "+", with: "-")
                        .replacingOccurrences(of: "/", with: "_")
                        .replacingOccurrences(of: "=", with: "")
                    return "http://127.0.0.1:\(port)/hls/\(token)/sub.m3u8?u=\(enc)"
                }
                return raw
            }.joined(separator: "\n")
        }

        struct Segment {
            let tags: [String]
            let uri: String
            let durationSec: Double
        }

        var header = [String]()
        var sections = [[Segment]]()
        var currentSection = [Segment]()
        var pendingTags = [String]()
        var pendingDuration = 0.0
        var inBody = false
        var hasEndList = false

        for rawLine in lines {
            let line = rawLine.trimmingCharacters(in: .whitespaces)
            if line.isEmpty { continue }
            let upper = line.uppercased()
            if upper.hasPrefix("#EXT-X-ENDLIST") {
                hasEndList = true
                continue
            }
            if upper.hasPrefix("#EXT-X-DISCONTINUITY") {
                inBody = true
                if !currentSection.isEmpty {
                    sections.append(currentSection)
                    currentSection = []
                }
                continue
            }
            if upper.hasPrefix("#EXT-X-KEY") {
                let fixed = rewriteKeyUri(line, baseUrl: baseUrl)
                if !inBody { header.append(fixed) } else { pendingTags.append(fixed) }
                continue
            }
            if upper.hasPrefix("#EXTINF:") {
                inBody = true
                let afterColon = line.dropFirst(8)
                let durPart = afterColon.split(separator: ",").first.map(String.init) ?? "0"
                pendingDuration = Double(durPart.trimmingCharacters(in: .whitespaces)) ?? 0
                pendingTags.append(line)
                continue
            }
            if line.hasPrefix("#") {
                if !inBody { header.append(line) } else { pendingTags.append(line) }
                continue
            }
            inBody = true
            let absUri = resolveUrl(baseUrl, ref: line)
            currentSection.append(Segment(tags: pendingTags, uri: absUri, durationSec: pendingDuration))
            pendingTags = []
            pendingDuration = 0
        }
        if !currentSection.isEmpty { sections.append(currentSection) }
        if sections.isEmpty { return m3u8Text }

        var keptSections = sections
        if stripAds && sections.count > 1 {
            var dirCounts = [String: Int]()
            for sec in sections {
                for seg in sec {
                    let dir = urlDirPrefix(seg.uri)
                    dirCounts[dir, default: 0] += 1
                }
            }
            let dominantDir = dirCounts.max(by: { $0.value < $1.value })?.key ?? ""
            let totalSegments = sections.reduce(0) { $0 + $1.count }

            let filtered = sections.enumerated().filter { idx, sec in
                let secDur = sec.reduce(0.0) { $0 + $1.durationSec }
                let secDir = sec.first.map { urlDirPrefix($0.uri) } ?? ""
                let looksShortAd = secDur >= 4.0 && secDur <= 48.0 && sec.count <= 18 && totalSegments >= 25
                let differentDirAd = !dominantDir.isEmpty && secDir != dominantDir && sec.count <= 20 && secDur <= 75.0
                let isMiddleAd = idx > 0 && idx < sections.count - 1 && looksShortAd
                return !(differentDirAd || isMiddleAd)
            }.map(\.element)
            if !filtered.isEmpty { keptSections = filtered }
        }

        var out = header
        for (idx, sec) in keptSections.enumerated() {
            if idx > 0 { out.append("#EXT-X-DISCONTINUITY") }
            for seg in sec {
                out.append(contentsOf: seg.tags)
                out.append(seg.uri)
            }
        }
        if hasEndList { out.append("#EXT-X-ENDLIST") }
        return out.joined(separator: "\n") + "\n"
    }

    private static func urlDirPrefix(_ url: String) -> String {
        let noQuery = url.split(separator: "?", maxSplits: 1).first.map(String.init) ?? url
        guard let slash = noQuery.lastIndex(of: "/") else { return "" }
        return String(noQuery[..<slash])
    }

    private static func rewriteKeyUri(_ line: String, baseUrl: String) -> String {
        guard let regex = try? NSRegularExpression(pattern: #"URI="([^"]+)""#),
              let match = regex.firstMatch(in: line, range: NSRange(line.startIndex..., in: line)),
              let range = Range(match.range(at: 1), in: line)
        else { return line }
        let abs = resolveUrl(baseUrl, ref: String(line[range]))
        return line.replacingCharacters(in: range, with: abs)
    }

    private static func resolveUrl(_ baseUrl: String, ref: String) -> String {
        if ref.lowercased().hasPrefix("http://") || ref.lowercased().hasPrefix("https://") { return ref }
        guard let base = URL(string: baseUrl), let resolved = URL(string: ref, relativeTo: base)?.absoluteURL else {
            return ref
        }
        return resolved.absoluteString
    }

    private static func queryParam(_ query: String, name: String) -> String? {
        for pair in query.split(separator: "&") {
            let kv = pair.split(separator: "=", maxSplits: 1)
            if kv.count == 2 && kv[0] == name {
                return String(kv[1]).removingPercentEncoding ?? String(kv[1])
            }
        }
        return nil
    }

    private func sendData(_ conn: NWConnection, _ data: Data) async -> Bool {
        await withCheckedContinuation { cont in
            conn.send(content: data, completion: .contentProcessed { err in
                cont.resume(returning: err == nil)
            })
        }
    }

    private static func parseRange(_ header: String?, total: Int64) -> (start: Int64, end: Int64, partial: Bool)? {
        guard let h = header?.trimmingCharacters(in: .whitespaces), h.lowercased().hasPrefix("bytes=") else {
            return (0, total - 1, false)
        }
        let spec = String(h.dropFirst(6)).split(separator: ",").first.map(String.init) ?? ""
        let parts = spec.split(separator: "-", omittingEmptySubsequences: false).map(String.init)
        guard parts.count == 2 else { return nil }
        let sStr = parts[0].trimmingCharacters(in: .whitespaces)
        let eStr = parts[1].trimmingCharacters(in: .whitespaces)

        if sStr.isEmpty {
            guard let suffix = Int64(eStr), suffix > 0 else { return nil }
            return (max(0, total - suffix), total - 1, true)
        }
        guard let start = Int64(sStr), start >= 0, start < total else { return nil }
        let end: Int64
        if eStr.isEmpty {
            end = total - 1
        } else {
            guard let parsedEnd = Int64(eStr), parsedEnd >= start else { return nil }
            end = min(parsedEnd, total - 1)
        }
        return (start, end, true)
    }
}

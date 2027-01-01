// SPDX-License-Identifier: GPL-3.0-only
// Native 127.0.0.1 HTTP Range decryption proxy for AVPlayer using Apple Network.framework (zero external dependencies)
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

        // Serve directly from decrypted prefix cache when fully covered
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

/// Loopback HTTP Range server serving decrypted MP4 directly to iOS AVPlayer (supports arbitrary scrubbing + PiP).
final class LocalDecryptServer {
    static let shared = LocalDecryptServer()

    private let queue = DispatchQueue(label: "com.family.hongguoios.localproxy", qos: .userInitiated, attributes: .concurrent)
    private let stateLock = NSLock()
    private var listener: NWListener?
    private(set) var port: UInt16 = 0
    private var currentToken: String = ""
    private var currentVideo: RemoteVideoSession?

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
        currentToken = token
        currentVideo = video
        stateLock.unlock()
        return URL(string: "http://127.0.0.1:\(p)/stream/\(token)/video.mp4")!
    }

    func unmount() {
        stateLock.lock()
        currentToken = ""
        currentVideo = nil
        stateLock.unlock()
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
        let path = String(parts[1])

        var headers = [String: String]()
        for line in lines.dropFirst() {
            if line.isEmpty { break }
            if let colon = line.firstIndex(of: ":") {
                let k = String(line[..<colon]).trimmingCharacters(in: .whitespaces).lowercased()
                let v = String(line[line.index(after: colon)...]).trimmingCharacters(in: .whitespaces)
                headers[k] = v
            }
        }

        stateLock.lock()
        let token = currentToken
        let video = currentVideo
        stateLock.unlock()

        guard let video = video, !token.isEmpty, path == "/stream/\(token)/video.mp4" else {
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

        let parsedRange = Self.parseRange(headers["range"], total: total)
        guard let range = parsedRange else {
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

        // Stream in 256 KiB decrypted chunks so AVPlayer starts instantly and seeks smoothly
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
                let ok = await sendData(conn, Data(decrypted))
                if !ok { break }
                cursor += Int64(decrypted.count)
                remaining -= Int64(decrypted.count)
            } catch {
                break
            }
        }
        conn.cancel()
    }

    private func sendData(_ conn: NWConnection, _ data: Data) async -> Bool {
        await withCheckedContinuation { continuation in
            conn.send(content: data, completion: .contentProcessed { err in
                continuation.resume(returning: err == nil)
            })
        }
    }

    static func parseRange(_ header: String?, total: Int64) -> (start: Int64, end: Int64, partial: Bool)? {
        guard let raw = header?.trimmingCharacters(in: .whitespaces), !raw.isEmpty else {
            return (0, total - 1, false)
        }
        guard raw.lowercased().hasPrefix("bytes=") else { return nil }
        let spec = String(raw.dropFirst(6)).split(separator: ",").first.map(String.init)?.trimmingCharacters(in: .whitespaces) ?? ""
        guard let dash = spec.firstIndex(of: "-") else { return nil }
        let startStr = String(spec[..<dash]).trimmingCharacters(in: .whitespaces)
        let endStr = String(spec[spec.index(after: dash)...]).trimmingCharacters(in: .whitespaces)
        if startStr.isEmpty {
            guard let suffix = Int64(endStr), suffix > 0 else { return nil }
            let start = max(0, total - suffix)
            return (start, total - 1, true)
        }
        guard let start = Int64(startStr), start >= 0, start < total else { return nil }
        let end: Int64
        if endStr.isEmpty {
            end = total - 1
        } else {
            guard let parsed = Int64(endStr) else { return nil }
            end = min(parsed, total - 1)
        }
        guard end >= start else { return nil }
        return (start, end, true)
    }
}

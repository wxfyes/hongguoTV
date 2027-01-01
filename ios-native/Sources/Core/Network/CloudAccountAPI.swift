// SPDX-License-Identifier: GPL-3.0-only
// Port of WebLogin.kt and CloudAccount.kt
import Foundation

final class WebLoginClient: NSObject, URLSessionTaskDelegate {
    static let baseURL = "https://hongguoduanju.com"
    private static let ua =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/141.0.0.0 Safari/537.36"

    struct QRSession {
        let imageData: Data
        let expiresIn: Int
        let appUrl: String
    }

    private var cookies = [HTTPCookie]()
    private var token = ""
    private lazy var session: URLSession = {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 15
        cfg.httpShouldSetCookies = false
        cfg.httpCookieAcceptPolicy = .never
        return URLSession(configuration: cfg, delegate: self, delegateQueue: nil)
    }()

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        completionHandler(nil) // Handle redirects manually to preserve domain cookies
    }

    static func mix(_ value: String) -> String {
        Array(value.utf8).map { String($0 ^ 5, radix: 16) }.joined()
    }

    func fetchQR() async throws -> QRSession {
        cookies.removeAll()
        let data = try await checkedCall(path: "/passport/web/get_qrcode/", params: ["next": "\(Self.baseURL)/"])
        let tk = HongguoAPI.str(data["token"])
        guard !tk.isEmpty else { throw HongguoAPIError.message("获取二维码 token 失败") }
        self.token = tk
        let b64 = HongguoAPI.str(data["qrcode"]).components(separatedBy: "base64,").last ?? ""
        guard let imgBytes = ByteUtils.decodeBase64(b64) else {
            throw HongguoAPIError.message("二维码图像解码失败")
        }
        let expiry = HongguoAPI.int64Val(data["expire_time"]) ?? 180
        let seconds: Int
        if expiry > 1_000_000_000 {
            seconds = Int(max(0, min(600, expiry - Int64(Date().timeIntervalSince1970))))
        } else {
            seconds = Int(max(0, min(600, expiry)))
        }
        let appUrl = Self.authorizationAppUrl(HongguoAPI.str(data["qrcode_index_url"]), token: tk)
        return QRSession(imageData: Data(imgBytes), expiresIn: seconds, appUrl: appUrl)
    }

    func pollConfirmed() async throws -> Bool {
        guard !token.isEmpty else { throw HongguoAPIError.message("请先获取二维码") }
        let data = try await checkedCall(
            path: "/passport/web/check_qrconnect/",
            params: ["next": "\(Self.baseURL)/", "token": token]
        )
        let status = HongguoAPI.str(data["status"])
        if status == "5" || status == "expired" {
            throw HongguoAPIError.message("二维码已过期，请重新获取")
        }
        if status == "3" || status == "confirmed" {
            let redirect = HongguoAPI.str(data["redirect_url"])
            if !redirect.isEmpty { try await finishRedirect(redirect) }
        }
        return hasSessionCookie()
    }

    func credentials() async throws -> AccountCredentials {
        guard hasSessionCookie() else { throw HongguoAPIError.message("尚未收到登录确认，请在红果 App 内点击确认") }
        _ = try? await checkedCall(path: "/passport/account/info/v2/")
        let now = Date()
        let active = cookies.filter { $0.expiresDate == nil || $0.expiresDate! > now }
        let header = active.map { "\($0.name)=\($0.value)" }.joined(separator: "; ")
        let registered = try? await DeviceSessionManager.shared.obtainProfile(session: HongguoAPI.shared.session)
        return AccountCredentials(
            cookie: header,
            deviceId: registered?.deviceId ?? VendorConstants.value(for: "device_id", in: VendorConstants.deviceOrdered),
            installId: registered?.installId ?? VendorConstants.value(for: "iid", in: VendorConstants.deviceOrdered)
        )
    }

    private func hasSessionCookie() -> Bool {
        let now = Date()
        return cookies.contains {
            ($0.name == "sessionid" || $0.name == "sessionid_ss") && ($0.expiresDate == nil || $0.expiresDate! > now)
        }
    }

    private func finishRedirect(_ value: String) async throws {
        guard var url = URL(string: value, relativeTo: URL(string: Self.baseURL))?.absoluteURL else { return }
        for _ in 0..<5 {
            guard url.scheme == "https", url.host == "hongguoduanju.com" else { return }
            var req = URLRequest(url: url)
            req.setValue(Self.ua, forHTTPHeaderField: "User-Agent")
            req.setValue("\(Self.baseURL)/", forHTTPHeaderField: "Referer")
            let (_, resp) = try await execute(req)
            if (300..<400).contains(resp.statusCode),
               let loc = resp.value(forHTTPHeaderField: "Location"),
               let next = URL(string: loc, relativeTo: url)?.absoluteURL {
                url = next
            } else {
                return
            }
        }
    }

    private func checkedCall(path: String, params: [String: String] = [:]) async throws -> [String: Any] {
        var comps = URLComponents(string: Self.baseURL + path)!
        var q: [URLQueryItem] = [
            URLQueryItem(name: "aid", value: "513755"),
            URLQueryItem(name: "passport_jssdk_version", value: "3.4.10"),
            URLQueryItem(name: "passport_jssdk_type", value: "normal"),
            URLQueryItem(name: "account_sdk_source", value: "web"),
            URLQueryItem(name: "is_from_ttaccountsdk", value: "1"),
            URLQueryItem(name: "language", value: "zh"),
        ]
        for (k, v) in params { q.append(URLQueryItem(name: k, value: v)) }
        comps.queryItems = q
        var req = URLRequest(url: comps.url!)
        req.setValue(Self.ua, forHTTPHeaderField: "User-Agent")
        req.setValue("\(Self.baseURL)/", forHTTPHeaderField: "Referer")
        req.setValue(Self.baseURL, forHTTPHeaderField: "Origin")
        req.setValue("application/json, text/javascript", forHTTPHeaderField: "Accept")
        if let csrf = cookies.first(where: { $0.name == "passport_csrf_token" })?.value {
            req.setValue(csrf, forHTTPHeaderField: "x-tt-passport-csrf-token")
        }
        let (data, _) = try await execute(req)
        guard let root = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              let inner = root["data"] as? [String: Any]
        else { throw HongguoAPIError.message("官网登录响应格式异常") }
        if HongguoAPI.str(root["message"]) != "success" {
            let desc = HongguoAPI.str(inner["description"])
            throw HongguoAPIError.message(desc.isEmpty ? "官网登录失败" : desc)
        }
        return inner
    }

    private func execute(_ request: URLRequest) async throws -> (Data, HTTPURLResponse) {
        var req = request
        let now = Date()
        let active = cookies.filter { $0.expiresDate == nil || $0.expiresDate! > now }
        if !active.isEmpty {
            req.setValue(active.map { "\($0.name)=\($0.value)" }.joined(separator: "; "), forHTTPHeaderField: "Cookie")
        }
        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse, let url = req.url else {
            throw HongguoAPIError.message("网络响应异常")
        }
        if let fields = http.allHeaderFields as? [String: String] {
            let parsed = HTTPCookie.cookies(withResponseHeaderFields: fields, for: url)
            for c in parsed {
                cookies.removeAll { $0.name == c.name && $0.domain == c.domain && $0.path == c.path }
                cookies.append(c)
            }
        }
        return (data, http)
    }

    private static func authorizationAppUrl(_ value: String, token: String) -> String {
        guard !value.isEmpty, !token.isEmpty,
              let u = URL(string: value),
              u.scheme == "https",
              u.host == "reading.snssdk.com",
              u.path == "/reading_offline/novelread/page/scan-code.html"
        else { return "" }
        return "dragon8662://webview?url=" + HongguoSigner.encode(value)
    }
}

final class CloudAccountClient {
    static let shared = CloudAccountClient()

    private func call(
        credentials: AccountCredentials,
        path: String,
        params: [(String, String)] = [],
        body: [UInt8]? = nil
    ) async throws -> [String: Any] {
        let verCode = body != nil ? "73932" : "72232"
        let verName = body != nil ? "7.3.9.32" : "7.2.2.32"
        let device = VendorConstants.mergeOrdered(VendorConstants.deviceOrdered, [
            ("device_id", credentials.deviceId.isEmpty ? "1905892595378490" : credentials.deviceId),
            ("iid", credentials.installId.isEmpty ? "1905892595382586" : credentials.installId),
            ("version_code", verCode), ("manifest_version_code", verCode),
            ("update_version_code", verCode), ("pv_player", verCode),
            ("version_name", verName),
        ])
        let s = HongguoSigner(device: device)
        let signed = s.sign(
            base: "https://api5-normal-sinfonlinea.fqnovel.com\(path)",
            values: VendorConstants.mergeOrdered(device, params),
            body: body
        )
        var headers = signed.headers
        headers["Cookie"] = credentials.cookie
        let root = try await HongguoAPI.shared.fetchJSON(url: signed.url, headers: headers, body: body, useCookies: false)
        let code = HongguoAPI.intVal(root["code"]) ?? -1
        guard code == 0 else {
            throw HongguoAPIError.message("账号接口不可用（错误码 \(code)），请重新登录")
        }
        return root
    }

    func fetchProfile(_ credentials: AccountCredentials) async throws -> CloudProfile {
        let root = try await call(credentials: credentials, path: "/reading/user/info/v1/")
        guard let data = root["data"] as? [String: Any] else {
            throw HongguoAPIError.message("账号资料为空")
        }
        let id = HongguoAPI.str(data["biz_user_id"])
        guard !id.isEmpty else {
            throw HongguoAPIError.message("该账号尚未在官方红果 App 激活资料，请先登录一次官方 App")
        }
        let nick = HongguoAPI.str(data["user_name"])
        return CloudProfile(id: id, nickname: nick.isEmpty ? "红果用户" : nick)
    }

    func fetchFavorites(_ credentials: AccountCredentials) async throws -> [CloudFavorite] {
        let root = try await call(credentials: credentials, path: "/reading/bookapi/bookshelf/video/info/v1/")
        let data = (root["data"] as? [String: Any]) ?? root
        let list = (data["book_shelf_info"] as? [[String: Any]])
            ?? (data["video_shelf_info"] as? [[String: Any]])
            ?? (data["data_list"] as? [[String: Any]])
            ?? []
        return list.compactMap { row in
            let info = (row["book_info"] as? [String: Any]) ?? (row["video_info"] as? [String: Any]) ?? row
            let id = HongguoAPI.str(info["book_id"]).isEmpty ? HongguoAPI.str(info["series_id"]) : HongguoAPI.str(info["book_id"])
            let title = HongguoAPI.str(info["book_name"]).isEmpty ? HongguoAPI.str(info["series_name"]) : HongguoAPI.str(info["book_name"])
            guard !id.isEmpty, !title.isEmpty else { return nil }
            let cover = URLSanitizer.normalizeCover(HongguoAPI.str(info["thumb_url"]).isEmpty ? HongguoAPI.str(info["series_cover"]) : HongguoAPI.str(info["thumb_url"]))
            let ep = HongguoAPI.intVal(info["serial_count"]) ?? HongguoAPI.intVal(info["episode_cnt"]) ?? 0
            let ts = HongguoAPI.int64Val(row["modify_time"]) ?? Int64(Date().timeIntervalSince1970 * 1000)
            return CloudFavorite(
                series: Series(id: id, title: title, cover: cover, description: HongguoAPI.str(info["abstract"]), badge: ep > 0 ? "全 \(ep) 集" : ""),
                collectedAt: ts
            )
        }
    }

    func setFavorite(_ credentials: AccountCredentials, seriesId: String, add: Bool) async throws {
        var entry: [String: Any] = [
            "book_id": seriesId,
            "book_type": 2,
            "modify_time": Int64(Date().timeIntervalSince1970 * 1000),
            "video_shelf_operate_type": add ? 0 : 1,
        ]
        if !add { entry["group_name"] = "" }
        var body: [String: Any] = [
            "is_cancelled": false,
            "update_bookshelf_video_list": [entry],
        ]
        if add {
            body["shark_extra"] = [
                "enter_from": "MainFragmentActivity",
                "previous_page": "",
                "page_list": "MainFragmentActivity",
                "is_active_behavior": "true",
                "inactive_type": "0",
            ]
        }
        let bytes = [UInt8](try JSONSerialization.data(withJSONObject: body))
        _ = try await call(credentials: credentials, path: "/reading/bookapi/bookshelf/video/update/v1/", body: bytes)
    }

    func fetchHistory(_ credentials: AccountCredentials) async throws -> [CloudProgress] {
        let root = try await call(
            credentials: credentials,
            path: "/reading/bookapi/read_progress/list/v1/",
            params: [("book_types", "2"), ("limit", "50")]
        )
        let rows = (root["video_data"] as? [[String: Any]])
            ?? ((root["data"] as? [String: Any])?["video_data"] as? [[String: Any]])
            ?? []
        var baseList = [CloudProgress]()
        for row in rows {
            let sid = HongguoAPI.str(row["book_id"])
            guard !sid.isEmpty else { continue }
            let epId = HongguoAPI.str(row["item_id"])
            let epIdx = max(0, (HongguoAPI.intVal(row["chapter_index"]) ?? 1) - 1)
            let pos = HongguoAPI.int64Val(row["progress_ms"]) ?? HongguoAPI.int64Val(row["play_progress"]) ?? 0
            let dur = HongguoAPI.int64Val(row["duration_ms"]) ?? 0
            let upd = HongguoAPI.int64Val(row["update_time"]) ?? 0
            baseList.append(CloudProgress(series: Series(id: sid, title: "剧集 \(sid)"), episodeId: epId, episodeIndex: epIdx, positionMs: pos, durationMs: dur, updatedAt: upd))
        }
        if baseList.isEmpty { return [] }
        let ids = baseList.map { $0.series.id }.joined(separator: ",")
        guard let metaRoot = try? await call(
            credentials: credentials,
            path: "/reading/bookapi/multi-detail/v1/",
            params: [("book_id", ids), ("book_type", "2")]
        ), let details = metaRoot["data"] as? [[String: Any]] else {
            return baseList
        }
        var map = [String: Series]()
        for row in details {
            let bid = HongguoAPI.str(row["book_id"])
            let name = HongguoAPI.str(row["book_name"])
            if bid.isEmpty || name.isEmpty { continue }
            let ep = HongguoAPI.intVal(row["serial_count"]) ?? 0
            map[bid] = Series(
                id: bid,
                title: name,
                cover: URLSanitizer.normalizeCover(HongguoAPI.str(row["thumb_url"])),
                description: HongguoAPI.str(row["abstract"]),
                badge: ep > 0 ? "全 \(ep) 集" : ""
            )
        }
        return baseList.map { p in
            CloudProgress(
                series: map[p.series.id] ?? p.series,
                episodeId: p.episodeId,
                episodeIndex: p.episodeIndex,
                positionMs: p.positionMs,
                durationMs: p.durationMs,
                updatedAt: p.updatedAt
            )
        }
    }
}

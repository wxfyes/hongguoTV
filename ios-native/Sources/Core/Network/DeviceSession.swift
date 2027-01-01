// SPDX-License-Identifier: GPL-3.0-only
// Port of DeviceRegister.kt and PlaybackDeviceSession.kt
import Foundation

final class DeviceSessionManager {
    static let shared = DeviceSessionManager()

    struct RegisteredProfile: Codable {
        let deviceId: String
        let installId: String
        let cdid: String
        let cookie: String

        var orderedValues: [(String, String)] {
            VendorConstants.mergeOrdered(VendorConstants.deviceOrdered, [
                ("device_id", deviceId),
                ("iid", installId),
                ("cdid", cdid),
            ])
        }
    }

    private static let magic: [UInt8] = [0x74, 0x63, 0x05, 0x10, 0x00, 0x00]
    private static let kdfSalt = ByteUtils.hex(
        "4dd4c2e6b83162090e52b3c7a6733ba41cb2462b829ab58a196b39db57177524f49baf7f08e8d68d26a72e37c1a95a2f1f05a51892aef2949732b62a38aadd58"
    )
    private static let registerURL =
        "https://log5-applog-lf.fqnovel.com/service/2/device_register/?tt_data=a&cronet_version=8d40f833_2026-03-03&ttnet_version=4.2.243.31-douyin&use_store_region_cookie=1"
    private static let defaultsKey = "hongguo.ios.registered_device_profile.v1"

    private let lock = NSLock()
    private var cached: RegisteredProfile?
    private var v5Signer: HongguoSigner?
    private var recSigner: HongguoSigner?

    private init() {
        if let data = UserDefaults.standard.data(forKey: Self.defaultsKey),
           let decoded = try? JSONDecoder().decode(RegisteredProfile.self, from: data),
           Self.isValidId(decoded.deviceId), Self.isValidId(decoded.installId) {
            self.cached = decoded
        }
    }

    static func ttEncrypt(_ data: [UInt8], randomBytes: [UInt8]? = nil) -> [UInt8] {
        let rnd = randomBytes ?? (0..<32).map { _ in UInt8.random(in: 0...255) }
        let derived = ByteUtils.sha512(ByteUtils.sha512(rnd) + kdfSalt)
        let body = ByteUtils.sha512(data) + data
        let pad = 16 - (body.count % 16)
        let padded = body + [UInt8](repeating: UInt8(pad), count: pad)
        let encrypted = ByteUtils.aesCBC(
            encrypt: true,
            pkcs7: false,
            key: Array(derived[0..<16]),
            iv: Array(derived[16..<32]),
            data: padded
        )
        return magic + rnd + encrypted
    }

    func existingProfile() -> RegisteredProfile? {
        lock.lock()
        defer { lock.unlock() }
        return cached
    }

    func signerForV5() -> HongguoSigner {
        lock.lock()
        defer { lock.unlock() }
        if let s = v5Signer { return s }
        let created = HongguoSigner(mobileV5: true)
        v5Signer = created
        return created
    }

    func signerForRecommendation(values: [(String, String)]) -> HongguoSigner {
        lock.lock()
        defer { lock.unlock() }
        if let s = recSigner { return s }
        let created = HongguoSigner(device: values, mobileV5: false)
        recSigner = created
        return created
    }

    func invalidate() {
        lock.lock()
        cached = nil
        v5Signer = nil
        recSigner = nil
        lock.unlock()
        UserDefaults.standard.removeObject(forKey: Self.defaultsKey)
    }

    func obtainProfile(session: URLSession, forceRotate: Bool = false) async throws -> RegisteredProfile {
        if !forceRotate, let existing = existingProfile() {
            return existing
        }
        let fresh = try await registerAnonymousDevice(session: session)
        lock.lock()
        cached = fresh
        v5Signer = HongguoSigner(mobileV5: true)
        recSigner = nil
        lock.unlock()
        if let encoded = try? JSONEncoder().encode(fresh) {
            UserDefaults.standard.set(encoded, forKey: Self.defaultsKey)
        }
        return fresh
    }

    func registerAnonymousDevice(session: URLSession) async throws -> RegisteredProfile {
        let now = Int64(Date().timeIntervalSince1970 * 1000)
        let cdid = UUID().uuidString.lowercased()
        let openudid = String(UUID().uuidString.replacingOccurrences(of: "-", with: "").prefix(16)).lowercased()
        let headerObj: [String: Any] = [
            "display_name": "红果免费短剧",
            "update_version_code": 73932,
            "manifest_version_code": 73932,
            "app_version_minor": "7.3.9.32",
            "aid": 8662,
            "channel": "update_64",
            "package": "com.phoenix.read",
            "app_version": "7.3.9.32",
            "version_code": 73932,
            "sdk_version": "3.7.0-rc.34-fanqie-xiaoshuo",
            "sdk_target_version": 29,
            "git_hash": "3a88f4e",
            "os": "Android",
            "os_version": "16",
            "os_api": 36,
            "device_model": "25053RT47C",
            "device_brand": "Redmi",
            "device_manufacturer": "Redmi",
            "cpu_abi": "arm64-v8a",
            "release_build": "b5e187f",
            "density_dpi": 520,
            "display_density": "mdpi",
            "resolution": "1280x2772",
            "language": "zh",
            "timezone": 8,
            "access": "wifi",
            "not_request_sender": 0,
            "carrier": "CHINA MOBILE",
            "mcc_mnc": "46000",
            "rom": "eng.root.20231116.160340",
            "rom_version": "W528JS release-keys",
            "cdid": cdid,
            "sig_hash": "56a962410c494bbaf0b58dba20cae56f",
            "openudid": openudid,
            "clientudid": UUID().uuidString.lowercased(),
            "ipv6_list": [],
            "region": "CN",
            "tz_name": "Asia/Shanghai",
            "tz_offset": 28800,
            "sim_region": "cn",
            "sim_serial_number": [],
            "oaid_may_support": false,
            "req_id": UUID().uuidString.lowercased(),
            "device_platform": "android",
            "custom": [
                "account_region_src": "fallback",
                "host_bit": 64,
                "account_region": "cn",
                "dragon_device_type": "phone",
            ],
            "pre_installed_channel": "",
            "apk_first_install_time": now,
            "is_system_app": 0,
            "sdk_flavor": "china",
            "guest_mode": 0,
        ]
        let payloadObj: [String: Any] = [
            "magic_tag": "ss_app_log",
            "header": headerObj,
            "_gen_time": now,
        ]
        let jsonData = try JSONSerialization.data(withJSONObject: payloadObj)
        let bodyBytes = Self.ttEncrypt(ByteUtils.gzip([UInt8](jsonData)))

        guard let url = URL(string: Self.registerURL) else {
            throw NSError(domain: "DeviceRegister", code: -1, userInfo: [NSLocalizedDescriptionKey: "注册地址无效"])
        }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.httpBody = Data(bodyBytes)
        req.setValue(VendorConstants.appUA, forHTTPHeaderField: "User-Agent")
        req.setValue("application/octet-stream;tt-data=a", forHTTPHeaderField: "Content-Type")
        req.setValue("gzip", forHTTPHeaderField: "log-encode-type")
        req.setValue("8662", forHTTPHeaderField: "x-ss-dp")
        req.setValue(String(now), forHTTPHeaderField: "x-ss-req-ticket")
        req.setValue("4.0.3.cn", forHTTPHeaderField: "x-vc-bdturing-sdk-version")
        req.setValue("101", forHTTPHeaderField: "lc")
        req.setValue("2", forHTTPHeaderField: "sdk-version")
        req.setValue("5051452", forHTTPHeaderField: "passport-sdk-version")
        req.setValue("-8|50:51:59:30:40:47:49:39", forHTTPHeaderField: "x-neptune")
        req.setValue(ByteUtils.hexString(ByteUtils.md5(bodyBytes), uppercase: true), forHTTPHeaderField: "x-ss-stub")
        req.httpShouldHandleCookies = false

        let (data, resp) = try await session.data(for: req)
        guard let http = resp as? HTTPURLResponse, (200..<300).contains(http.statusCode) else {
            throw NSError(domain: "DeviceRegister", code: -2, userInfo: [NSLocalizedDescriptionKey: "播放设备注册失败，请稍后重试"])
        }
        guard let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            throw NSError(domain: "DeviceRegister", code: -3, userInfo: [NSLocalizedDescriptionKey: "设备注册响应格式异常"])
        }
        let deviceId = Self.stringValue(json["device_id_str"]) ?? Self.stringValue(json["device_id"]) ?? ""
        let installId = Self.stringValue(json["install_id_str"]) ?? Self.stringValue(json["install_id"]) ?? ""
        guard Self.isValidId(deviceId), Self.isValidId(installId) else {
            throw NSError(domain: "DeviceRegister", code: -4, userInfo: [NSLocalizedDescriptionKey: "服务端拒绝设备注册，请稍后重试"])
        }

        let allowedCookies: Set<String> = ["install_id", "ttreq", "store-region", "store-region-src"]
        var cookiePairs = [String: String]()
        if let headers = http.allHeaderFields as? [String: String] {
            let parsed = HTTPCookie.cookies(withResponseHeaderFields: headers, for: url)
            for c in parsed where allowedCookies.contains(c.name) {
                cookiePairs[c.name] = c.value
            }
        }
        let cookieHeader = cookiePairs.map { "\($0.key)=\($0.value)" }.joined(separator: "; ")
        return RegisteredProfile(deviceId: deviceId, installId: installId, cdid: cdid, cookie: cookieHeader)
    }

    private static func isValidId(_ s: String) -> Bool {
        !s.isEmpty && s != "0" && s.count <= 30 && s.allSatisfy { $0.isASCII && $0.isNumber }
    }

    private static func stringValue(_ any: Any?) -> String? {
        if let s = any as? String, !s.isEmpty { return s }
        if let n = any as? NSNumber { return n.stringValue }
        return nil
    }
}

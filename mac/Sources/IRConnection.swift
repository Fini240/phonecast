import Foundation

struct IRPhone {
    let origin: String
    let token: String

    init(_ link: String) throws {
        let input = link.trimmingCharacters(in: .whitespacesAndNewlines)
        let invalid = IRFailure.message(tr("Copy the private IR link from PhoneCast on Android."))
        guard let match = input.wholeMatch(of: #/http:\/\/100\.([0-9]{1,3})\.([0-9]{1,3})\.([0-9]{1,3}):8794\/#([0-9a-f]{48})/#),
              let b = UInt8(match.1), (64...127).contains(b), let c = UInt8(match.2), let d = UInt8(match.3)
            else { throw invalid }
        origin = "http://100.\(b).\(c).\(d):8794"
        token = String(match.4)
    }
}

actor IRConnection {
    static let shared = IRConnection()
    private let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.httpShouldSetCookies = false
        config.urlCache = nil
        config.connectionProxyDictionary = [:]
        return URLSession(configuration: config, delegate: NoRedirect.shared, delegateQueue: nil)
    }()
    private var toggles = Set<String>()
    private var sending = false
    private var helperInstalled: Bool {
        FileManager.default.fileExists(atPath: "/Library/LaunchDaemons/com.finn.ir-remote.plist")
    }

    private func request(_ path: String, phone: IRPhone? = nil, body: Data? = nil) async throws -> Data {
        let origin = phone?.origin ?? "http://127.0.0.1:8790"
        guard let url = URL(string: origin + "/" + path) else { throw URLError(.badURL) }
        var req = URLRequest(url: url, timeoutInterval: 7)
        if let phone {
            req.httpMethod = "POST"
            req.setValue(phone.origin, forHTTPHeaderField: "Origin")
            req.setValue(phone.token, forHTTPHeaderField: "X-PhoneCast")
        } else if let body {
            req.httpMethod = "POST"
            req.httpBody = body
            req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        let (data, response) = try await session.data(for: req)
        guard (response as? HTTPURLResponse)?.statusCode == 200 else {
            if phone == nil, let message = try? JSONDecoder().decode([String:String].self, from: data)["error"] {
                throw IRFailure.message(message)
            }
            throw IRFailure.message(tr("Check the blaster or reconnect with a fresh private link."))
        }
        return data
    }

    func connect(_ phone: IRPhone?) async throws -> String {
        if let phone {
            let data = try await request("library", phone: phone)
            guard String(decoding: data.prefix(100), as: UTF8.self).contains("\t") else { throw URLError(.badServerResponse) }
            return tr("Phone connected")
        }
        guard helperInstalled else { return try UsbBridge.shared.infrared(nil) }
        struct Status: Decodable {
            let connected: Bool
            let dry: Bool
            let variant, error: String?
        }
        // The installed helper owns the interface on Macs with Apple's CDC driver.
        _ = try await request("api/reconnect", body: Data("{}".utf8))
        let status = try JSONDecoder().decode(Status.self, from: await request("api/status"))
        guard status.connected, !status.dry, let variant = status.variant else {
            throw IRFailure.message(status.error ?? tr("Plug an OCRustar blaster into this Mac."))
        }
        return "OCRustar " + variant
    }

    func send(_ key: IRButton, profile: String, phone: IRPhone?) async throws -> String {
        guard !sending else { throw IRFailure.message(tr("Blaster busy")) }
        sending = true
        defer { sending = false }
        if let phone {
            if profile != "epson" {
                // Check the button index against the host before sending, in case
                // the installed library on the phone differs from this build.
                let names = try await request("keys/" + profile, phone: phone)
                let labels = String(decoding: names, as: UTF8.self).components(separatedBy: "\n")
                guard let last = key.id.split(separator: "/").last, let i = Int(last),
                      labels.indices.contains(i), labels[i] == key.name else {
                    throw IRFailure.message(tr("Update PhoneCast on both devices to match their IR libraries."))
                }
            }
            return String(decoding: try await request(key.id, phone: phone), as: UTF8.self)
        }
        var signal = key.variants[0]
        if key.variants.count == 2 && !toggles.insert(profile).inserted {
            toggles.remove(profile)
            signal = key.variants[1]
        }
        guard helperInstalled else { return try UsbBridge.shared.infrared(signal) }
        let raw: [String:Any] = ["type":"raw", "frequency":signal.hz, "data":try signal.durations()]
        let body = try JSONSerialization.data(withJSONObject: ["signal":raw])
        let data = try await request("api/send", body: body)
        struct Reply: Decodable { let ok: Bool }
        guard try JSONDecoder().decode(Reply.self, from: data).ok else { throw URLError(.badServerResponse) }
        return tr("Sent to USB")
    }
}

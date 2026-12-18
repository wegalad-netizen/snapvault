import SwiftUI
import UIKit
import CryptoKit
import AVFoundation
import AVKit

// MARK: - Models

enum Platform: String {
    case youtube = "YouTube"
    case tiktok = "TikTok"
    case facebook = "Facebook"
    case unknown = "Unknown"
}

struct FormatOption: Identifiable {
    let id: String
    var label: String
    var kind: String // Video / Audio / Video + Audio
    var container: String
    var url: String? = nil
    var videoURL: String? = nil
    var audioURL: String? = nil
    var sizeBytes: Int64? = nil
    var headers: [String: String] = [:]
    var videoHeaders: [String: String] = [:]
    var audioHeaders: [String: String] = [:]
    var fallbackURLs: [String] = []
    var isCombined: Bool { videoURL != nil && audioURL != nil }
}

struct VideoInfo {
    var platform: Platform
    var title: String
    var author: String? = nil
    var durationSeconds: Int? = nil
    var thumbnailURL: String? = nil
    var sourceURL: String
    var formats: [FormatOption]
}

struct HistoryEntry: Codable, Identifiable {
    var id: String
    var platform: String
    var title: String
    var sourceURL: String
    var formatLabel: String
    var fileName: String
    var filePath: String?
    var thumbnailURL: String?
    var downloadedAt: Double
}

struct LibraryItem: Identifiable {
    var id: String { filePath }
    var filePath: String
    var name: String
    var sizeBytes: Int64
    var isAudio: Bool
    var url: URL { URL(fileURLWithPath: filePath) }
}

struct ExtractFailure: LocalizedError {
    var text: String
    var errorDescription: String? { text }
}

func exMsg(_ s: String) -> ExtractFailure { ExtractFailure(text: s) }

func formatSize(_ bytes: Int64?) -> String {
    guard let b = bytes, b > 0 else { return "Unknown size" }
    let kb = Double(b) / 1024.0
    let mb = kb / 1024.0
    let gb = mb / 1024.0
    if gb >= 1.0 { return String(format: "%.2f GB", gb) }
    if mb >= 1.0 { return String(format: "%.1f MB", mb) }
    if kb >= 1.0 { return String(format: "%.1f KB", kb) }
    return "\(b) B"
}

func formatDuration(_ total: Int?) -> String {
    guard let t = total, t > 0 else { return "" }
    let m = t / 60
    let s = t % 60
    let h = m / 60
    let mm = m % 60
    return h > 0 ? String(format: "%d:%02d:%02d", h, mm, s) : String(format: "%d:%02d", mm, s)
}

func sanitizeFileName(_ raw: String, maxLength: Int = 80) -> String {
    let bad: Set<Character> = ["\\", "/", ":", "*", "?", "\"", "<", ">", "|", "\n", "\r", "\t"]
    var cleaned = raw.map { bad.contains($0) ? "_" : $0 }
    var out = String(cleaned)
    while out.contains("  ") { out = out.replacingOccurrences(of: "  ", with: " ") }
    while out.hasPrefix(" ") || out.hasPrefix(".") { out.removeFirst() }
    while out.hasSuffix(" ") || out.hasSuffix(".") { out.removeLast() }
    cleaned = Array(out)
    if cleaned.isEmpty { return "video" }
    if cleaned.count > maxLength { cleaned = Array(Array(cleaned).prefix(maxLength)) }
    return String(cleaned)
}

func mimeContainer(_ mime: String?) -> String {
    guard let m = mime, !m.isEmpty else { return "mp4" }
    let main = m.split(separator: ";").first.map(String.init) ?? m
    let subtype = main.split(separator: "/").last.map(String.init) ?? main
    switch subtype.lowercased() {
    case "mp4", "x-m4v": return "mp4"
    case "webm": return "webm"
    case "3gpp": return "3gp"
    case "mpeg": return "mp3"
    case "x-m4a", "aac": return "m4a"
    default: return subtype.lowercased()
    }
}

// MARK: - HTTP + JSON helpers

let DESKTOP_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
let BROWSER_UA = "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

func httpData(urlString: String, method: String = "GET", headers: [String: String] = [:], body: Data? = nil) async throws -> (Data, URL) {
    guard let url = URL(string: urlString) else { throw exMsg("Invalid URL") }
    var req = URLRequest(url: url)
    req.httpMethod = method
    req.httpBody = body
    for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
    let (data, resp) = try await URLSession.shared.data(for: req)
    if let http = resp as? HTTPURLResponse, !(200..<300).contains(http.statusCode) {
        throw exMsg("HTTP \(http.statusCode) while fetching \(url.host ?? urlString)")
    }
    return (data, resp.url ?? url)
}

func httpString(urlString: String, method: String = "GET", headers: [String: String] = [:], body: Data? = nil) async throws -> (String, URL) {
    let (data, finalURL) = try await httpData(urlString: urlString, method: method, headers: headers, body: body)
    return (String(data: data, encoding: .utf8) ?? "", finalURL)
}

func headSize(urlString: String, headers: [String: String]) async -> Int64? {
    guard let url = URL(string: urlString) else { return nil }
    var req = URLRequest(url: url)
    req.httpMethod = "HEAD"
    for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
    if let (_, resp) = try? await URLSession.shared.data(for: req),
       let http = resp as? HTTPURLResponse,
       let cl = http.value(forHTTPHeaderField: "Content-Length"),
       let v = Int64(cl), v > 0 {
        return v
    }
    return nil
}

typealias JDict = [String: Any]

func jdict(_ v: Any?) -> JDict? { v as? JDict }
func jarr(_ v: Any?) -> [Any]? { v as? [Any] }
func jstr(_ d: JDict?, _ k: String) -> String {
    guard let d = d, let v = d[k] as? String else { return "" }
    return v
}
func jint(_ d: JDict?, _ k: String) -> Int {
    guard let d = d else { return 0 }
    if let n = d[k] as? NSNumber { return n.intValue }
    if let s = d[k] as? String { return Int(s) ?? 0 }
    return 0
}
func jlong(_ d: JDict?, _ k: String) -> Int64 {
    guard let d = d else { return 0 }
    if let n = d[k] as? NSNumber { return n.int64Value }
    if let s = d[k] as? String { return Int64(s) ?? 0 }
    return 0
}
func parseJSONData(_ data: Data) -> Any? {
    try? JSONSerialization.jsonObject(with: data, options: [])
}
func parseJSONString(_ s: String) -> Any? {
    guard let d = s.data(using: .utf8) else { return nil }
    return parseJSONData(d)
}

func regexGroup(_ pattern: String, _ input: String, at: Int = 1) -> String? {
    guard let re = try? NSRegularExpression(pattern: pattern) else { return nil }
    let range = NSRange(input.startIndex..<input.endIndex, in: input)
    guard let m = re.firstMatch(in: input, range: range), m.numberOfRanges > at,
          let r = Range(m.range(at: at), in: input) else { return nil }
    return String(input[r])
}

func decodeHtmlEntities(_ raw: String) -> String {
    var s = raw
    s = s.replacingOccurrences(of: "&amp;", with: "&")
        .replacingOccurrences(of: "&quot;", with: "\"")
        .replacingOccurrences(of: "&lt;", with: "<")
        .replacingOccurrences(of: "&gt;", with: ">")
        .replacingOccurrences(of: "&#39;", with: "'")
        .replacingOccurrences(of: "&apos;", with: "'")
    for _ in 0..<20 {
        // &#1234; and &#x1F600;
        if let dec = regexGroup("&#(\\d+);", s) {
            let code = UInt32(Int(dec) ?? 0)
            let rep = UnicodeScalar(code).map { String(Character($0)) } ?? " "
            s = s.replacingOccurrences(of: "&#\(dec);", with: rep)
            continue
        }
        if let hex = regexGroup("&#x([0-9a-fA-F]+);", s.lowercased()) {
            let needle = regexGroup("&#x[0-9a-fA-F]+;", s) ?? ""
            if let code = UInt32(hex, radix: 16), let scalar = UnicodeScalar(code) {
                s = s.replacingOccurrences(of: needle, with: String(Character(scalar)))
                continue
            }
        }
        break
    }
    return s
}

func unescapeEmbedded(_ raw: String) -> String {
    let chars = Array(raw)
    var out = ""
    var i = 0
    while i < chars.count {
        let c = chars[i]
        if c == "\\", i + 1 < chars.count {
            let n = chars[i + 1]
            if n == "u", i + 5 < chars.count {
                let hex = String(chars[(i + 2)...(i + 5)])
                if let code = UInt32(hex, radix: 16), let scalar = UnicodeScalar(code) {
                    out.append(Character(scalar))
                    i += 6
                    continue
                }
            }
            let rep: Character = n == "n" ? "\n" : (n == "t" ? "\t" : n)
            out.append(rep)
            i += 2
            continue
        }
        out.append(c)
        i += 1
    }
    return out
}

func embeddedField(_ html: String, _ key: String) -> String? {
    let needle = "\"" + key + "\":\""
    guard let r = html.range(of: needle) else { return nil }
    var idx = r.upperBound
    var out = ""
    let chars = Array(html)
    // Work on indices into the character array for escape handling.
    let start = html.distance(from: html.startIndex, to: idx)
    var j = start
    while j < chars.count {
        let c = chars[j]
        if c == "\\", j + 1 < chars.count {
            let n = chars[j + 1]
            if n == "u", j + 5 < chars.count {
                let hex = String(chars[(j + 2)...(j + 5)])
                if let code = UInt32(hex, radix: 16), let scalar = UnicodeScalar(code) {
                    out.append(Character(scalar))
                }
                j += 6
                idx = html.index(html.startIndex, offsetBy: min(j, chars.count))
                continue
            }
            out.append(n == "n" ? "\n" : (n == "t" ? "\t" : n))
            j += 2
            continue
        }
        if c == "\"" { break }
        out.append(c)
        j += 1
    }
    return out.isEmpty ? nil : out
}

// MARK: - Platform detection + routing

enum Router {
    static func detect(_ raw: String) -> Platform {
        let u = raw.lowercased()
        if u.contains("youtube.com") || u.contains("youtu.be") { return .youtube }
        if u.contains("tiktok.com") { return .tiktok }
        if u.contains("facebook.com") || u.contains("fb.watch") || u.contains("fb.com/") { return .facebook }
        return .unknown
    }

    static func extract(_ raw: String) async throws -> VideoInfo {
        let url = raw.trimmingCharacters(in: .whitespacesAndNewlines)
        if url.isEmpty { throw exMsg("Paste a video link first") }
        switch detect(url) {
        case .youtube: return try await YouTubeExtractor.extract(url)
        case .tiktok: return try await TikTokExtractor().extract(url)
        case .facebook: return try await FacebookExtractor.extract(url)
        case .unknown:
            throw exMsg("Unsupported link. Paste a YouTube, TikTok or Facebook video link.")
        }
    }
}

// MARK: - YouTube

enum YouTubeExtractor {

    static func videoId(_ url: String) -> String? {
        let patterns = [
            "[?&]v=([\\w-]{6,})",
            "youtu\\.be/([\\w-]{6,})",
            "/shorts/([\\w-]{6,})",
            "/embed/([\\w-]{6,})",
            "/live/([\\w-]{6,})",
            "/v/([\\w-]{6,})"
        ]
        for p in patterns {
            if let id = regexGroup(p, url) { return id }
        }
        return nil
    }

    static func androidCtx() -> [String: Any] {
        ["clientName": "ANDROID", "clientVersion": "21.26.364", "androidSdkVersion": 30,
         "userAgent": "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip",
         "osName": "Android", "osVersion": "11"]
    }
    static func iosProducerCtx() -> [String: Any] {
        ["clientName": "IOS_PRODUCER", "clientVersion": "0.147.945", "deviceMake": "Apple",
         "deviceModel": "iPhone16,2",
         "userAgent": "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
         "osName": "iPhone", "osVersion": "18.3.2.22D82"]
    }
    static func visionCtx() -> [String: Any] {
        ["clientName": "VISIONOS", "clientVersion": "1.02", "deviceMake": "Apple",
         "deviceModel": "RealityDevice17,1",
         "userAgent": "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
         "osName": "visionOS", "osVersion": "26.5.23O471"]
    }

    static func player(videoId: String, ctxBase: [String: Any], num: Int, ua: String, visitor: String?) async throws -> JDict {
        var client = ctxBase
        client["hl"] = "en"
        client["gl"] = "US"
        if let visitor = visitor, !visitor.isEmpty { client["visitorData"] = visitor }
        let body: [String: Any] = [
            "videoId": videoId,
            "context": ["client": client, "user": ["lockedSafetyMode": false], "request": ["useSsl": true]],
            "contentCheckOk": true,
            "racyCheckOk": true,
            "playbackContext": ["contentPlaybackContext": ["html5Preference": "HTML5_PREF_WANTS"]]
        ]
        let bodyData = try JSONSerialization.data(withJSONObject: body, options: [])
        var headers: [String: String] = [
            "Content-Type": "application/json",
            "User-Agent": ua,
            "X-YouTube-Client-Name": String(num),
            "X-YouTube-Client-Version": (ctxBase["clientVersion"] as? String) ?? "",
            "Accept-Language": "en-US,en;q=0.9"
        ]
        if let visitor = visitor, !visitor.isEmpty { headers["X-Goog-Visitor-Id"] = visitor }
        let (data, _) = try await httpData(
            urlString: "https://www.youtube.com/youtubei/v1/player?prettyPrint=false",
            method: "POST", headers: headers, body: bodyData)
        guard let obj = parseJSONData(data) as? JDict else {
            throw exMsg("YouTube returned an unreadable response")
        }
        return obj
    }

    static func fetchVisitorData(_ id: String) async -> String? {
        do {
            let (page, _) = try await httpString(
                urlString: "https://www.youtube.com/watch?v=\(id)&hl=en",
                headers: ["User-Agent": DESKTOP_UA, "Accept-Language": "en-US,en;q=0.9"])
            if let v = regexGroup("\"visitorData\":\"(.*?)\"", page) {
                return unescapeEmbedded(v)
            }
        } catch {}
        return nil
    }

    static func extract(_ rawUrl: String) async throws -> VideoInfo {
        guard let id = videoId(rawUrl) else {
            throw exMsg("Could not find a YouTube video ID in that link")
        }
        let visitor = await fetchVisitorData(id)
        let androidUA = "com.google.android.youtube/21.26.364 (Linux; U; Android 11) gzip"
        let iosUA = "com.google.ios.youtubeproducer/0.147.945 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)"

        let androidResp = try await player(videoId: id, ctxBase: androidCtx(), num: 3, ua: androidUA, visitor: visitor)
        let playability = jdict(androidResp["playabilityStatus"])
        let status = jstr(playability, "status")
        if status != "OK", androidResp["streamingData"] == nil {
            let reason = jstr(playability, "reason")
            throw exMsg(reason.isEmpty ? "YouTube refused this video (status: \(status))" : "YouTube: \(reason)")
        }

        let iosResp = try? await player(videoId: id, ctxBase: iosProducerCtx(), num: 92, ua: iosUA, visitor: visitor)
        let visionResp = try? await player(videoId: id, ctxBase: visionCtx(), num: 101,
                                            ua: "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
                                            visitor: visitor)

        let details = jdict(androidResp["videoDetails"])
        let title = jstr(details, "title").isEmpty ? "YouTube video" : jstr(details, "title")
        let authorRaw = jstr(details, "author")
        let duration = Int(jstr(details, "lengthSeconds"))
        var thumbnail: String? = nil
        if let thumbs = jarr(jdict(details?["thumbnail"])?["thumbnails"]) {
            for t in thumbs { if let d = jdict(t), !jstr(d, "url").isEmpty { thumbnail = jstr(d, "url") } }
        }

        var formats: [FormatOption] = []

        func adaptiveDicts(_ resp: JDict?) -> [JDict] {
            guard let sd = jdict(resp?["streamingData"]), let a = jarr(sd["adaptiveFormats"]) else { return [] }
            return a.compactMap { jdict($0) }
        }

        let iosAdaptive = adaptiveDicts(iosResp)
        var videos: [JDict] = []
        var audios: [JDict] = []
        for f in iosAdaptive {
            if jstr(f, "url").isEmpty { continue }
            let mime = jstr(f, "mimeType")
            if mime.hasPrefix("video/mp4") { videos.append(f) }
            else if mime.hasPrefix("audio/mp4") { audios.append(f) }
        }
        // Merge higher-resolution MP4 tracks from VISIONOS (true width/height metadata).
        var knownHeights = Set(videos.map { jint($0, "height") })
        for f in adaptiveDicts(visionResp) {
            if !jstr(f, "mimeType").hasPrefix("video/mp4") { continue }
            if jstr(f, "url").isEmpty { continue }
            let h = jint(f, "height")
            if knownHeights.insert(h).inserted { videos.append(f) }
        }

        let bestAudio = audios.first(where: { jint($0, "itag") == 140 }) ??
            audios.max(by: { jlong($0, "bitrate") < jlong($1, "bitrate") })
        if let bestAudio = bestAudio {
            let audioURL = jstr(bestAudio, "url")
            let audioSize = Int64(jstr(bestAudio, "contentLength"))
            let iosHeaders = ["User-Agent": iosUA]
            let sortedVideos = videos.sorted(by: { jint($0, "height") > jint($1, "height") })
            for v in sortedVideos {
                let h = jint(v, "height")
                var label = jstr(v, "qualityLabel")
                if label.isEmpty { label = "\(h)p" }
                if h >= 4320, !label.contains("8K") { label += " (8K)" }
                else if h >= 2160 && h < 4320 && !label.contains("4K") { label += " (4K)" }
                let vSize = Int64(jstr(v, "contentLength"))
                formats.append(FormatOption(
                    id: "yt-v\(jint(v, "itag"))", label: label, kind: "Video + Audio", container: "mp4",
                    videoURL: jstr(v, "url"), audioURL: audioURL,
                    sizeBytes: (vSize ?? 0) + (audioSize ?? 0) > 0 ? (vSize ?? 0) + (audioSize ?? 0) : nil,
                    videoHeaders: iosHeaders, audioHeaders: iosHeaders))
            }
            formats.append(FormatOption(
                id: "yt-a\(jint(bestAudio, "itag"))", label: "Audio only", kind: "Audio", container: "m4a",
                url: audioURL, sizeBytes: audioSize, headers: iosHeaders))
        }

        if let sd = jdict(androidResp["streamingData"]), let muxed = jarr(sd["formats"]) {
            for item in muxed {
                guard let f = jdict(item) else { continue }
                let u = jstr(f, "url")
                if u.isEmpty { continue }
                var label = jstr(f, "qualityLabel")
                if label.isEmpty { label = "360p" }
                formats.append(FormatOption(
                    id: "yt-m\(jint(f, "itag"))", label: label, kind: "Video",
                    container: mimeContainer(jstr(f, "mimeType")), url: u,
                    sizeBytes: Int64(jstr(f, "contentLength")),
                    headers: ["User-Agent": androidUA]))
            }
        }

        var seen = Set<String>()
        let deduped = formats.filter { seen.insert("\($0.label)|\($0.kind)").inserted }
        if deduped.isEmpty {
            throw exMsg("No downloadable formats were returned for this video")
        }

        return VideoInfo(
            platform: .youtube, title: title,
            author: authorRaw.isEmpty ? nil : authorRaw,
            durationSeconds: duration, thumbnailURL: thumbnail,
            sourceURL: "https://www.youtube.com/watch?v=\(id)",
            formats: deduped)
    }
}

// MARK: - Facebook

enum FacebookExtractor {

    static func findVideoId(_ url: String) -> String? {
        let patterns = [
            "[?&]v=(\\d+)",
            "/videos/(\\d+)",
            "/reel/(\\d+)",
            "video_id=(\\d+)",
            "/watch/\\?v=(\\d+)"
        ]
        for p in patterns {
            if let id = regexGroup(p, url) { return id }
        }
        return nil
    }

    static func metaContent(_ html: String, _ property: String) -> String? {
        if let v = regexGroup("<meta[^>]*property=\"\(property)\"[^>]*content=\"([^\"]*)\"", html) { return v }
        return regexGroup("<meta[^>]*content=\"([^\"]*)\"[^>]*property=\"\(property)\"", html)
    }

    static func findVideoIdInHtml(_ html: String) -> String? {
        if let og = metaContent(html, "og:url") {
            if let id = findVideoId(decodeHtmlEntities(og)) { return id }
        }
        if let canon = regexGroup("<link[^>]*rel=\"canonical\"[^>]*href=\"([^\"]+)\"", html) {
            if let id = findVideoId(decodeHtmlEntities(canon)) { return id }
        }
        let patterns = [
            "(?:/videos/|/reel/)(\\d{8,})",
            "watch/\\?v=(\\d{8,})",
            "video_id[\"']?\\s*[:=]\\s*[\"']?(\\d{8,})"
        ]
        for p in patterns {
            if let id = regexGroup(p, html) { return id }
        }
        return nil
    }

    static func extract(_ rawUrl: String) async throws -> VideoInfo {
        let headers = ["User-Agent": DESKTOP_UA, "Accept-Language": "en-US,en;q=0.9"]
        let urlOnly = regexGroup("https?://\\S+", rawUrl)?.trimmingCharacters(in: CharacterSet(charactersIn: ",\"'")) ?? rawUrl

        var resolvedId = findVideoId(urlOnly)
        if resolvedId == nil {
            let agents = [
                "facebookexternalhit/1.1 (+http://www.facebook.com/externalhit_uatext.php)",
                DESKTOP_UA,
                BROWSER_UA
            ]
            for ua in agents {
                do {
                    let (body, finalURL) = try await httpString(
                        urlString: urlOnly,
                        headers: ["User-Agent": ua, "Accept-Language": "en-US,en;q=0.9"])
                    resolvedId = findVideoId(finalURL.absoluteString) ?? findVideoIdInHtml(body)
                    if resolvedId != nil { break }
                } catch {}
            }
        }
        guard let videoId = resolvedId else {
            throw exMsg("Could not read that Facebook link. Copy the video link again from the Facebook app's Share menu and try once more.")
        }

        let (embedHtml, _) = try await httpString(
            urlString: "https://www.facebook.com/video/embed?video_id=\(videoId)",
            headers: headers)
        let hd = embeddedField(embedHtml, "hd_src")
        let sd = embeddedField(embedHtml, "sd_src")
        if (hd ?? "").isEmpty && (sd ?? "").isEmpty {
            throw exMsg("That Facebook video is private or unavailable without login. Try a public video link.")
        }

        let dlHeaders = ["User-Agent": DESKTOP_UA, "Referer": "https://www.facebook.com/"]
        var formats: [FormatOption] = []
        if let hd = hd, !hd.isEmpty {
            formats.append(FormatOption(id: "fb-hd", label: "HD", kind: "Video", container: "mp4",
                                         url: hd, sizeBytes: await headSize(urlString: hd, headers: dlHeaders),
                                         headers: dlHeaders))
        }
        if let sd = sd, !sd.isEmpty {
            formats.append(FormatOption(id: "fb-sd", label: "SD", kind: "Video", container: "mp4",
                                         url: sd, sizeBytes: await headSize(urlString: sd, headers: dlHeaders),
                                         headers: dlHeaders))
        }

        var title: String? = nil
        var thumbnail: String? = nil
        if let (watchHtml, _) = try? await httpString(urlString: "https://www.facebook.com/watch/?v=\(videoId)", headers: headers) {
            thumbnail = metaContent(watchHtml, "og:image")
            if let ogTitle = metaContent(watchHtml, "og:title") {
                let decoded = decodeHtmlEntities(ogTitle)
                let parts = decoded.split(separator: "|").map { $0.trimmingCharacters(in: .whitespaces) }.filter { !$0.isEmpty }
                if parts.count >= 2 { title = parts[1] }
                else if parts.count == 1 { title = parts[0] }
            }
            if title == nil {
                title = regexGroup("<title>([^<]*)</title>", watchHtml).map {
                    decodeHtmlEntities($0).replacingOccurrences(of: "| Facebook", with: "").trimmingCharacters(in: .whitespaces)
                }
            }
        }
        let durationStr = regexGroup("\"duration_s\":(\\d+)", embedHtml)
        return VideoInfo(
            platform: .facebook,
            title: title ?? "Facebook video \(videoId)",
            author: nil,
            durationSeconds: durationStr.flatMap { Int($0) },
            thumbnailURL: thumbnail,
            sourceURL: "https://www.facebook.com/watch/?v=\(videoId)",
            formats: formats)
    }
}

// MARK: - TikTok

final class TikTokExtractor {

    var cookies: [String: String] = [:]

    func cookieHeader() -> String? {
        if cookies.isEmpty { return nil }
        return cookies.map { "\($0.key)=\($0.value)" }.joined(separator: "; ")
    }

    func absorb(_ resp: URLResponse) {
        guard let http = resp as? HTTPURLResponse else { return }
        for (_, value) in http.allHeaderFields {
            guard let v = value as? String else { continue }
            let pair = v.split(separator: ";").first.map(String.init) ?? ""
            if let eq = pair.firstIndex(of: "=") {
                let name = String(pair[..<eq]).trimmingCharacters(in: .whitespaces)
                let val = String(pair[pair.index(after: eq)...]).trimmingCharacters(in: .whitespaces)
                if !name.isEmpty { cookies[name] = val }
            }
        }
    }

    func fetchOnce(_ urlString: String) async throws -> (String, URL) {
        var headers: [String: String] = [
            "User-Agent": DESKTOP_UA,
            "Accept-Language": "en-US,en;q=0.9",
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"
        ]
        if let c = cookieHeader() { headers["Cookie"] = c }
        guard let url = URL(string: urlString) else { throw exMsg("Invalid TikTok URL") }
        var req = URLRequest(url: url)
        for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
        let (data, resp) = try await URLSession.shared.data(for: req)
        absorb(resp)
        if let http = resp as? HTTPURLResponse, !(200..<300).contains(http.statusCode) {
            throw exMsg("TikTok returned HTTP \(http.statusCode)")
        }
        return (String(data: data, encoding: .utf8) ?? "", resp.url ?? url)
    }

    func attrClass(_ html: String, _ id: String) -> String? {
        guard let r = html.range(of: "id=\"\(id)\"") else { return nil }
        let end = html.index(r.lowerBound, offsetBy: 600, limitedBy: html.endIndex) ?? html.endIndex
        let window = String(html[r.lowerBound..<end])
        return regexGroup("class=\"([^\"]*)\"", window)
    }

    func solveChallenge(_ html: String) -> Bool {
        guard let cs = attrClass(html, "cs"), let wci = attrClass(html, "wci") else { return false }
        guard let csData = Data(base64Encoded: cs),
              let dataObj = parseJSONData(csData) as? JDict,
              let v = jdict(dataObj["v"]) else { return false }
        let prefix = Data(base64Encoded: jstr(v, "a")) ?? Data()
        let expectedData = Data(base64Encoded: jstr(v, "c")) ?? Data()
        let expectedHex = expectedData.map { String(format: "%02x", $0) }.joined()
        var found: Int? = nil
        for i in 0...1_000_000 {
            var input = Data(prefix)
            input.append(String(i).data(using: .utf8)!)
            let digest = SHA256.hash(data: input)
            let hex = digest.map { String(format: "%02x", $0) }.joined()
            if hex == expectedHex { found = i; break }
            if i > 20000 && i % 20000 == 0 { /* solutions are usually tiny */ }
        }
        guard let answer = found else { return false }
        var mutable = dataObj
        mutable["d"] = String(answer).data(using: .utf8)?.base64EncodedString() ?? ""
        guard let jsonData = try? JSONSerialization.data(withJSONObject: mutable, options: []),
              let jsonStr = String(data: jsonData, encoding: .utf8) else { return false }
        cookies[wci] = jsonStr.data(using: .utf8)?.base64EncodedString() ?? ""
        if let rci = attrClass(html, "rci"), let rs = attrClass(html, "rs"), !rci.isEmpty, !rs.isEmpty {
            cookies[rci] = rs
        }
        if let rsId = attrClass(html, "rs_id"), !rsId.isEmpty {
            cookies["waforigin_id"] = rsId
        }
        return true
    }

    func fetchPage(_ url: String) async throws -> (String, URL) {
        var result = try await fetchOnce(url)
        if result.0.contains("id=\"cs\""), solveChallenge(result.0) {
            result = try await fetchOnce(url)
        }
        return result
    }

    func sortedURLList(_ obj: JDict) -> [String] {
        var list: [String] = []
        if let arr = jarr(obj["UrlList"]) ?? jarr(obj["url_list"]) {
            for item in arr {
                if let s = item as? String, !s.isEmpty, !list.contains(s) { list.append(s) }
            }
        }
        return list.sorted(by: { $0.hasPrefix("https://") && !$1.hasPrefix("https://") })
    }

    func flexibleURL(_ value: Any?) -> String? {
        if let s = value as? String { return s.isEmpty ? nil : s }
        if let d = jdict(value) {
            if let first = sortedURLList(d).first { return first }
            let u = jstr(d, "url")
            if !u.isEmpty { return u }
            let src = jstr(d, "src")
            if !src.isEmpty { return src }
        }
        return nil
    }

    func extract(_ rawUrl: String) async throws -> VideoInfo {
        var target = rawUrl
        if rawUrl.contains("vm.tiktok.com") || rawUrl.contains("vt.tiktok.com") {
            do {
                let resolved = try await fetchOnce(rawUrl)
                target = resolved.1.absoluteString
            } catch {
                throw exMsg("Could not open that TikTok short link")
            }
        }
        let fetchURL = target.contains("?") ? target : target + "?lang=en"
        let (html, finalURL) = try await fetchPage(fetchURL)
        let canonical = String(finalURL.absoluteString.split(separator: "?").first ?? Substring(finalURL.absoluteString))

        guard let scriptStart = html.range(of: "<script id=\"__UNIVERSAL_DATA_FOR_REHYDRATION__\"") else {
            throw exMsg("TikTok did not return video data. The video may be private or removed.")
        }
        let afterStart = html[scriptStart.upperBound...]
        guard let gt = afterStart.firstIndex(of: ">"),
              let endTag = afterStart.range(of: "</script>", range: afterStart.index(after: gt)..<afterStart.endIndex) else {
            throw exMsg("TikTok did not return video data. The video may be private or removed.")
        }
        let jsonText = String(afterStart[afterStart.index(after: gt)..<endTag.lowerBound])
        guard let root = parseJSONString(jsonText) as? JDict,
              let scope = jdict(root["__DEFAULT_SCOPE__"]) else {
            throw exMsg("TikTok did not return video data")
        }
        let detail = jdict(scope["webapp.video-detail"])
        let status = jint(detail, "statusCode")
        let item = jdict(jdict(detail?["itemInfo"])?["itemStruct"])
        guard let item = item else {
            switch status {
            case 10204:
                throw exMsg("TikTok blocked this video for your network (IP blocked). Switch to mobile data or a VPN and try again.")
            case 10216, 10222:
                throw exMsg("This TikTok post is private and needs an account that can view it.")
            default:
                throw exMsg("Video not available (status \(status)). It may be private, removed, or region-locked.")
            }
        }

        let video = jdict(item["video"])
        let authorObj = jdict(item["author"])
        let title = jstr(item, "desc").isEmpty ? "TikTok video" : jstr(item, "desc")
        let authorRaw = jstr(authorObj, "uniqueId")
        let dur = jint(video, "duration")
        let thumbnail = flexibleURL(video?["cover"]) ?? flexibleURL(video?["originCover"])

        let dlHeaders: [String: String] = [
            "User-Agent": DESKTOP_UA,
            "Referer": canonical,
            "Accept": "*/*"
        ]
        var formats: [FormatOption] = []
        var seen = Set<String>()
        func addFormat(_ f: FormatOption) {
            let key = f.url ?? ""
            if !key.isEmpty && seen.insert(key).inserted { formats.append(f) }
        }

        let musicURLStr = flexibleURL(jdict(item["music"])?["playUrl"])
        func isHevcVideoOnly(_ url: String, _ dicts: [JDict?]) -> Bool {
            var haystacks = [url.lowercased()]
            for d in dicts {
                for k in ["CodecType", "codecType", "GearName", "gear_name", "Codec", "codec"] {
                    let v = jstr(d, k).lowercased()
                    if !v.isEmpty { haystacks.append(v) }
                }
            }
            return haystacks.contains { $0.contains("hevc") || $0.contains("h265") || $0.contains("bytevc") }
        }

        if let bitrateInfo = jarr(video?["bitrateInfo"]) {
            var entries: [(br: Int, urls: [String], h: Int, hevc: Bool)] = []
            for itemAny in bitrateInfo {
                guard let b = jdict(itemAny), let playAddr = jdict(b["PlayAddr"]) else { continue }
                var urls = sortedURLList(playAddr)
                if urls.isEmpty {
                    let src = jstr(playAddr, "src")
                    if !src.isEmpty { urls = [src] }
                }
                if urls.isEmpty { continue }
                entries.append((jint(b, "Bitrate"), urls, jint(playAddr, "Height"), isHevcVideoOnly(urls.first ?? "", [b, playAddr])))
            }
            entries.sort(by: { $0.br > $1.br })
            for e in entries {
                let baseLabel = e.h > 0 ? "\(e.h)p" : "HD"
                let size: Int64? = (e.br > 0 && dur > 0) ? Int64(e.br) * Int64(dur) / 8 : nil
                if e.hevc, let musicURLStr = musicURLStr, let firstURL = e.urls.first {
                    addFormat(FormatOption(id: "tt-br-\(formats.count)", label: baseLabel, kind: "Video + Audio",
                                           container: "mp4", videoURL: firstURL, audioURL: musicURLStr,
                                           sizeBytes: size, headers: dlHeaders,
                                           videoHeaders: dlHeaders, audioHeaders: dlHeaders))
                } else {
                    let label = e.hevc ? "\(baseLabel) (no sound)" : baseLabel
                    addFormat(FormatOption(id: "tt-br-\(formats.count)", label: label, kind: "Video",
                                           container: "mp4", url: e.urls.first, sizeBytes: size,
                                           headers: dlHeaders, fallbackURLs: Array(e.urls.dropFirst())))
                }
            }
        }
        if let u = flexibleURL(video?["playAddr"]) {
            if isHevcVideoOnly(u, []), let musicURLStr = musicURLStr {
                addFormat(FormatOption(id: "tt-play", label: "Best quality", kind: "Video + Audio", container: "mp4",
                                       videoURL: u, audioURL: musicURLStr, headers: dlHeaders,
                                       videoHeaders: dlHeaders, audioHeaders: dlHeaders))
            } else {
                addFormat(FormatOption(id: "tt-play", label: "Best quality", kind: "Video", container: "mp4",
                                       url: u, headers: dlHeaders))
            }
        }
        if let u = flexibleURL(video?["downloadAddr"]) {
            addFormat(FormatOption(id: "tt-dl", label: "With watermark", kind: "Video", container: "mp4",
                                   url: u, headers: dlHeaders))
        }
        if let music = jdict(item["music"]), let u = flexibleURL(music["playUrl"]) {
            addFormat(FormatOption(id: "tt-music", label: "Music / audio", kind: "Audio", container: "m4a",
                                   url: u, headers: dlHeaders))
        }
        if formats.isEmpty {
            throw exMsg("No downloadable media found. The post may be classified or login-gated.")
        }
        return VideoInfo(
            platform: .tiktok, title: title,
            author: authorRaw.isEmpty ? nil : authorRaw,
            durationSeconds: dur > 0 ? dur : nil,
            thumbnailURL: thumbnail, sourceURL: canonical, formats: formats)
    }
}

// MARK: - Downloader

final class BackgroundDownloadManager: NSObject, URLSessionDownloadDelegate {
    static let shared = BackgroundDownloadManager()

    private var session: URLSession? = nil
    private var continuations: [Int: CheckedContinuation<URL, Error>] = [:]
    private var destinations: [Int: URL] = [:]
    private let lock = NSLock()
    var backgroundCompletionHandler: (() -> Void)? = nil

    func ensureSession() {
        if session != nil { return }
        let config = URLSessionConfiguration.background(withIdentifier: "com.snapvault.downloads")
        config.isDiscretionary = false
        let queue = OperationQueue()
        queue.maxConcurrentOperationCount = 1
        session = URLSession(configuration: config, delegate: self, delegateQueue: queue)
        session?.getTasksWithCompletionHandler { _, _, downloadTasks in
            for task in downloadTasks {
                if let destStr = task.taskDescription, let dest = URL(string: destStr) {
                    self.lock.lock()
                    self.destinations[task.taskIdentifier] = dest
                    self.lock.unlock()
                }
            }
            self.callBackgroundCompletionIfIdle()
        }
    }

    func callBackgroundCompletionIfIdle() {
        lock.lock()
        let idle = continuations.isEmpty
        lock.unlock()
        if idle {
            backgroundCompletionHandler?()
            backgroundCompletionHandler = nil
        }
    }

    func download(request: URLRequest, dest: URL) async throws -> URL {
        ensureSession()
        guard let session = session else { throw exMsg("Background download session unavailable") }
        return try await withCheckedThrowingContinuation { (cont: CheckedContinuation<URL, Error>) in
            let task = session.downloadTask(with: request)
            task.taskDescription = dest.absoluteString
            lock.lock()
            continuations[task.taskIdentifier] = cont
            destinations[task.taskIdentifier] = dest
            lock.unlock()
            task.resume()
        }
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        lock.lock()
        let cont = continuations.removeValue(forKey: downloadTask.taskIdentifier)
        let dest = destinations.removeValue(forKey: downloadTask.taskIdentifier)
        lock.unlock()
        guard let cont = cont, let dest = dest else { return }
        do {
            if let http = downloadTask.response as? HTTPURLResponse, !(200..<300).contains(http.statusCode) {
                throw exMsg("Download failed: HTTP \(http.statusCode) from \(http.url?.host ?? "")")
            }
            if FileManager.default.fileExists(atPath: dest.path) {
                try FileManager.default.removeItem(at: dest)
            }
            try FileManager.default.copyItem(at: location, to: dest)
            cont.resume(returning: dest)
        } catch {
            cont.resume(throwing: error)
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.lock()
        let cont = continuations.removeValue(forKey: task.taskIdentifier)
        _ = destinations.removeValue(forKey: task.taskIdentifier)
        lock.unlock()
        if let error = error {
            cont?.resume(throwing: error)
        } else if let cont = cont {
            cont.resume(throwing: exMsg("Download ended without a file"))
        }
        callBackgroundCompletionIfIdle()
    }
}

enum Downloader {

    static func libraryDirectory() -> URL {
        let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        let dir = docs.appendingPathComponent("SnapVault", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    static func uniqueURL(in dir: URL, fileName: String) -> URL {
        var candidate = dir.appendingPathComponent(fileName)
        if !FileManager.default.fileExists(atPath: candidate.path) { return candidate }
        let base = (fileName as NSString).deletingPathExtension
        let ext = (fileName as NSString).pathExtension
        var i = 2
        while true {
            let name = ext.isEmpty ? "\(base) (\(i))" : "\(base) (\(i)).\(ext)"
            candidate = dir.appendingPathComponent(name)
            if !FileManager.default.fileExists(atPath: candidate.path) { return candidate }
            i += 1
        }
    }

    static func downloadToFile(urlString: String, headers: [String: String], dest: URL) async throws {
        var attempt = 0
        while true {
            do {
                guard let url = URL(string: urlString) else { throw exMsg("Invalid download URL") }
                var req = URLRequest(url: url)
                for (k, v) in headers { req.setValue(v, forHTTPHeaderField: k) }
                _ = try await BackgroundDownloadManager.shared.download(request: req, dest: dest)
                return
            } catch let e as ExtractFailure {
                attempt += 1
                if attempt >= 3 { throw e }
                try? await Task.sleep(nanoseconds: UInt64(1_000_000_000 * attempt))
            } catch {
                attempt += 1
                if attempt >= 3 { throw error }
                try? await Task.sleep(nanoseconds: UInt64(1_000_000_000 * attempt))
            }
        }
    }

    static func mux(videoURL: URL, audioURL: URL?, outURL: URL) async throws {
        let videoAsset = AVURLAsset(url: videoURL)
        let composition = AVMutableComposition()
        guard let vTrack = videoAsset.tracks(withMediaType: .video).first else {
            throw exMsg("No video track in downloaded file")
        }
        let vDuration = vTrack.timeRange.duration
        if let newTrack = composition.addMutableTrack(withMediaType: .video, preferredTrackID: kCMPersistentTrackID_Invalid) {
            try newTrack.insertTimeRange(CMTimeRangeMake(start: .zero, duration: vDuration), of: vTrack, at: .zero)
        }
        if let audioURL = audioURL, let aTrack = AVURLAsset(url: audioURL).tracks(withMediaType: .audio).first {
            let aDuration = CMTimeMinimum(aTrack.timeRange.duration, vDuration)
            if let newAudio = composition.addMutableTrack(withMediaType: .audio, preferredTrackID: kCMPersistentTrackID_Invalid) {
                try? newAudio.insertTimeRange(CMTimeRangeMake(start: .zero, duration: aDuration), of: aTrack, at: .zero)
            }
        }
        guard let exporter = AVAssetExportSession(asset: composition, presetName: "AVAssetPresetHighestQuality") else {
            throw exMsg("Could not create video exporter on this device")
        }
        exporter.outputURL = outURL
        exporter.outputFileType = AVFileType.mp4
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            exporter.exportAsynchronously {
                cont.resume()
            }
        }
        guard exporter.status == .completed else {
            let reason = exporter.error?.localizedDescription ?? "export failed"
            throw exMsg("Merging HD video + audio failed: \(reason). Try a lower quality.")
        }
    }

    static func exportEdited(sourceURL: URL, baseName: String, trimStart: Double, trimEnd: Double,
                             voiceURL: URL?, voiceOffset: Double, musicURL: URL?, musicOffset: Double,
                             origGain: Float, voiceGain: Float,
                             segments: [(start: Double, end: Double)] = []) async throws -> URL {
        let asset = AVURLAsset(url: sourceURL)
        let composition = AVMutableComposition()
        let segs: [(start: Double, end: Double)] = segments.isEmpty ? [(trimStart, trimEnd)] : segments
        guard let vTrack = asset.tracks(withMediaType: .video).first,
              let cv = composition.addMutableTrack(withMediaType: .video, preferredTrackID: kCMPersistentTrackID_Invalid) else {
            throw exMsg("No video track in that file")
        }
        var placements: [(start: Double, end: Double, at: Double)] = []
        var cursor: Double = 0
        for seg in segs {
            let dur = max(0, seg.end - seg.start)
            let r = CMTimeRange(start: CMTime(seconds: seg.start, preferredTimescale: 600),
                                duration: CMTime(seconds: dur, preferredTimescale: 600))
            try cv.insertTimeRange(r, of: vTrack, at: CMTime(seconds: cursor, preferredTimescale: 600))
            placements.append((seg.start, seg.end, cursor))
            cursor += dur
        }

        var mixParams: [AVMutableAudioMixInputParameters] = []
        func addAudioTrack(url: URL, sourceStart: Double, duration: Double, at: Double, volume: Float) {
            let a = AVURLAsset(url: url)
            guard let src = a.tracks(withMediaType: .audio).first,
                  let ct = composition.addMutableTrack(withMediaType: .audio, preferredTrackID: kCMPersistentTrackID_Invalid) else { return }
            let srcRange = CMTimeRange(start: CMTime(seconds: max(0, sourceStart), preferredTimescale: 600),
                                       duration: CMTime(seconds: max(0, duration), preferredTimescale: 600))
            try? ct.insertTimeRange(srcRange, of: src, at: CMTime(seconds: max(0, at), preferredTimescale: 600))
            let p = AVMutableAudioMixInputParameters(track: ct)
            p.setVolume(volume, at: .zero)
            mixParams.append(p)
        }
        if let oa = asset.tracks(withMediaType: .audio).first,
           let ct = composition.addMutableTrack(withMediaType: .audio, preferredTrackID: kCMPersistentTrackID_Invalid) {
            for p in placements {
                let r = CMTimeRange(start: CMTime(seconds: p.start, preferredTimescale: 600),
                                    duration: CMTime(seconds: p.end - p.start, preferredTimescale: 600))
                try? ct.insertTimeRange(r, of: oa, at: CMTime(seconds: p.at, preferredTimescale: 600))
            }
            let param = AVMutableAudioMixInputParameters(track: ct)
            param.setVolume(origGain, at: .zero)
            mixParams.append(param)
        }
        if let voiceURL = voiceURL {
            let vDur = AVURLAsset(url: voiceURL).duration.seconds
            for p in placements {
                let segStart = max(voiceOffset, p.start)
                let segEnd = min(voiceOffset + vDur, p.end)
                if segEnd > segStart {
                    addAudioTrack(url: voiceURL, sourceStart: segStart - voiceOffset,
                                  duration: segEnd - segStart, at: p.at + (segStart - p.start), volume: voiceGain)
                }
            }
        }
        if let musicURL = musicURL {
            let mDur = AVURLAsset(url: musicURL).duration.seconds
            for p in placements {
                let segStart = max(musicOffset, p.start)
                let segEnd = min(musicOffset + mDur, p.end)
                if segEnd > segStart {
                    addAudioTrack(url: musicURL, sourceStart: segStart - musicOffset,
                                  duration: segEnd - segStart, at: p.at + (segStart - p.start), volume: 0.7)
                }
            }
        }
        let audioMix = AVMutableAudioMix()
        audioMix.inputParameters = mixParams
        guard let exporter = AVAssetExportSession(asset: composition, presetName: "AVAssetPresetHighestQuality") else {
            throw exMsg("Could not create exporter on this device")
        }
        let out = uniqueURL(in: libraryDirectory(), fileName: sanitizeFileName(baseName) + " (edited).mp4")
        exporter.outputURL = out
        exporter.outputFileType = AVFileType.mp4
        exporter.audioMix = audioMix
        await withCheckedContinuation { (cont: CheckedContinuation<Void, Never>) in
            exporter.exportAsynchronously {
                cont.resume()
            }
        }
        guard exporter.status == .completed else {
            throw exMsg("Export failed: \(exporter.error?.localizedDescription ?? "unknown")")
        }
        return out
    }

    /// Returns (fileName, finalURL). Progress is textual (URLSession download has its own limits here).
    static func download(info: VideoInfo, format: FormatOption, includeSound: Bool = true,
                         progress: @escaping (String) -> Void) async throws -> (String, URL) {
        if !includeSound && format.kind == "Audio" {
            throw exMsg("Audio-only formats need the sound option turned on")
        }
        let baseName = sanitizeFileName(info.title)
        let ext = format.kind == "Audio" ? (format.container == "m4a" ? "m4a" : format.container) : "mp4"
        let fileName = "\(baseName).\(ext)"
        let libDir = libraryDirectory()
        let tmpDir = FileManager.default.temporaryDirectory.appendingPathComponent("dl-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tmpDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tmpDir) }

        if format.isCombined, !includeSound, let vURL = format.videoURL {
            progress("Downloading video (no sound)…")
            let vFile = tmpDir.appendingPathComponent("video.mp4")
            try await downloadToFile(urlString: vURL, headers: format.videoHeaders, dest: vFile)
            progress("Saving to SnapVault folder…")
            let dest = uniqueURL(in: libDir, fileName: fileName.hasSuffix(".mp4") ? fileName : "\(baseName).mp4")
            if FileManager.default.fileExists(atPath: dest.path) { try? FileManager.default.removeItem(at: dest) }
            try FileManager.default.copyItem(at: vFile, to: dest)
            return (dest.lastPathComponent, dest)
        }

        if includeSound, format.isCombined, let vURL = format.videoURL, let aURL = format.audioURL {
            progress("Downloading HD video track…")
            let vFile = tmpDir.appendingPathComponent("video.mp4")
            let aFile = tmpDir.appendingPathComponent("audio.m4a")
            let outFile = tmpDir.appendingPathComponent("out.mp4")
            try await downloadToFile(urlString: vURL, headers: format.videoHeaders, dest: vFile)
            progress("Downloading audio…")
            try await downloadToFile(urlString: aURL, headers: format.audioHeaders, dest: aFile)
            progress("Merging HD video + audio…")
            try await mux(videoURL: vFile, audioURL: aFile, outURL: outFile)
            progress("Saving to SnapVault folder…")
            let dest = uniqueURL(in: libDir, fileName: fileName.hasSuffix(".mp4") ? fileName : "\(baseName).mp4")
            if FileManager.default.fileExists(atPath: dest.path) { try? FileManager.default.removeItem(at: dest) }
            try FileManager.default.copyItem(at: outFile, to: dest)
            return (dest.lastPathComponent, dest)
        }

        guard let primary = format.url else { throw exMsg("Missing download URL") }
        let candidates = ([primary] + format.fallbackURLs).uniqued
        var lastError: Error? = nil
        for (index, candidate) in candidates.enumerated() {
            do {
                progress(index == 0 ? "Downloading…" : "Downloading (mirror \(index + 1))…")
                let tmpFile = tmpDir.appendingPathComponent("single-\(index).part")
                try await downloadToFile(urlString: candidate, headers: format.headers, dest: tmpFile)
                let sourceFile: URL
                if includeSound {
                    sourceFile = tmpFile
                } else {
                    progress("Removing sound track…")
                    let stripped = tmpDir.appendingPathComponent("silent-\(index).mp4")
                    try await mux(videoURL: tmpFile, audioURL: nil, outURL: stripped)
                    sourceFile = stripped
                }
                let dest = uniqueURL(in: libDir, fileName: fileName)
                try FileManager.default.copyItem(at: sourceFile, to: dest)
                return (dest.lastPathComponent, dest)
            } catch {
                lastError = error
            }
        }
        throw exMsg("All download links failed. Last error: \(lastError?.localizedDescription ?? "unknown")")
    }
}

extension Array where Element: Hashable {
    var uniqued: [Element] {
        var seen = Set<Element>()
        return filter { seen.insert($0).inserted }
    }
}

// MARK: - History store

final class HistoryStore: ObservableObject {
    @Published var entries: [HistoryEntry] = []

    private var fileURL: URL {
        let docs = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        return docs.appendingPathComponent("history.json")
    }

    init() { load() }

    func load() {
        guard let data = try? Data(contentsOf: fileURL),
              let decoded = try? JSONDecoder().decode([HistoryEntry].self, from: data) else { return }
        entries = decoded.sorted(by: { $0.downloadedAt > $1.downloadedAt })
    }

    func save() {
        if let data = try? JSONEncoder().encode(entries) {
            try? data.write(to: fileURL, options: [.atomic])
        }
    }

    func add(_ entry: HistoryEntry) {
        entries.insert(entry, at: 0)
        save()
    }

    func delete(id: String) {
        entries.removeAll { $0.id == id }
        save()
    }

    func clear() {
        entries = []
        save()
    }
}

// MARK: - Player

struct PlayerView: UIViewControllerRepresentable {
    let player: AVPlayer
    func makeUIViewController(context: Context) -> AVPlayerViewController {
        let vc = AVPlayerViewController()
        vc.player = player
        vc.showsPlaybackControls = false
        return vc
    }
    func updateUIViewController(_ uiViewController: AVPlayerViewController, context: Context) {}
}

struct PlayerScreen: View {
    let url: URL
    let title: String
    @Environment(\.dismiss) var dismiss
    @State private var player: AVPlayer? = nil
    @State private var isPlaying = false
    @State private var loopA: Double? = nil
    @State private var loopB: Double? = nil
    @State private var loopEnabled = false
    @State private var speed: Float = 1
    @State private var timeObserver: Any? = nil
    @State private var currentSec: Double = 0
    @State private var bookmarks: [Double] = []
    @State private var scriptText: String = ""
    @State private var showScript = false

    func bookmarksKey() -> String {
        let digest = SHA256.hash(data: Data(url.absoluteString.utf8))
        return String(digest.map { String(format: "%02x", $0) }.joined().prefix(16))
    }

    func loadBookmarks() {
        if let data = UserDefaults.standard.data(forKey: bookmarksKey()),
           let decoded = try? JSONDecoder().decode([Double].self, from: data) {
            bookmarks = decoded.sorted()
        }
        scriptText = UserDefaults.standard.string(forKey: "script_\(bookmarksKey())") ?? ""
    }

    func saveBookmarks() {
        if let data = try? JSONEncoder().encode(bookmarks) {
            UserDefaults.standard.set(data, forKey: bookmarksKey())
        }
    }

    func togglePlay() {
        guard let player = player else { return }
        if isPlaying {
            player.pause()
            isPlaying = false
        } else {
            player.rate = speed
            isPlaying = true
        }
    }

    var body: some View {
        ZStack(alignment: .topLeading) {
            Color.black.ignoresSafeArea()
            VStack {
                if let player = player {
                    PlayerView(player: player)
                        .ignoresSafeArea(edges: .top)
                }
                HStack {
                    Button(action: {
                        if let a = loopA { Text("A \(formatDuration(Int(a)))") } else { Text("Set A") }
                    }) { Text(loopA.map { "A \(formatDuration(Int($0)))" } ?? "Set A") }
                    Button(action: togglePlay) {
                        Image(systemName: isPlaying ? "pause.circle.fill" : "play.circle.fill")
                            .font(.largeTitle)
                            .foregroundColor(.white)
                    }
                    Button(action: {
                        loopB = player?.currentTime().seconds
                    }) { Text(loopB.map { "B \(formatDuration(Int($0)))" } ?? "Set B") }
                }
                Toggle("Loop A-B", isOn: $loopEnabled)
                    .foregroundColor(.white)
                    .disabled(loopA == nil || loopB == nil)
                Picker("Speed", selection: $speed) {
                    Text("0.5x").tag(Float(0.5))
                    Text("1x").tag(Float(1))
                    Text("1.5x").tag(Float(1.5))
                    Text("2x").tag(Float(2))
                }
                .pickerStyle(.segmented)
                .onChange(of: speed) { newSpeed in
                    if isPlaying { player?.rate = newSpeed }
                }
                if !bookmarks.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack {
                            ForEach(bookmarks.indices, id: \.self) { i in
                                Button(formatDuration(Int(bookmarks[i]))) {
                                    player?.seek(to: CMTime(seconds: bookmarks[i], preferredTimescale: 600))
                                }
                                .buttonStyle(.bordered)
                                .tint(.white)
                            }
                        }
                    }
                }
                if !scriptText.isEmpty {
                    let scriptLines = scriptText.components(separatedBy: "\n")
                    ScrollViewReader { proxy in
                        ScrollView {
                            LazyVStack(alignment: .leading, spacing: 2) {
                                ForEach(Array(scriptLines.enumerated()), id: \.offset) { idx, line in
                                    Text(line.isEmpty ? " " : line)
                                        .frame(maxWidth: .infinity, alignment: .leading)
                                        .id(idx)
                                }
                            }
                            .padding()
                        }
                        .onChange(of: currentSec) { newSec in
                            guard let dur = player?.currentItem?.duration.seconds, dur > 0, !scriptLines.isEmpty else { return }
                            let frac = min(1, max(0, newSec / dur))
                            let target = min(scriptLines.count - 1, Int(frac * Double(scriptLines.count)))
                            withAnimation(.linear(duration: 0.3)) {
                                proxy.scrollTo(target, anchor: .center)
                            }
                        }
                    }
                    .frame(height: 140)
                    .background(Color.gray.opacity(0.25))
                    .cornerRadius(12)
                }
                HStack {
                    Button("Bookmark") {
                        let t = player?.currentTime().seconds ?? 0
                        if !bookmarks.contains(t) {
                            bookmarks.append(t)
                            bookmarks.sort()
                            saveBookmarks()
                        }
                    }
                    Button("Script") { showScript = true }
                    if !bookmarks.isEmpty {
                        Button("Clear marks") {
                            bookmarks = []
                            saveBookmarks()
                        }
                    }
                }
                .foregroundColor(.white)
                Spacer()
            }
            HStack {
                Button(action: { dismiss() }) {
                    Image(systemName: "xmark.circle.fill")
                        .font(.title2)
                        .foregroundColor(.white)
                }
                Text(title)
                    .font(.headline)
                    .foregroundColor(.white)
                    .lineLimit(1)
                Spacer()
            }
            .padding()
        }
        .sheet(isPresented: $showScript) {
            NavigationView {
                VStack {
                    TextEditor(text: $scriptText)
                        .padding()
                    Button("Save script") {
                        UserDefaults.standard.set(scriptText, forKey: "script_\(bookmarksKey())")
                        showScript = false
                    }
                    .padding()
                    Spacer()
                }
                .navigationTitle("Teleprompter script")
            }
        }
        .onAppear {
            loadBookmarks()
            if player == nil {
                let p = AVPlayer(url: url)
                player = p
                p.rate = speed
                isPlaying = true
            }
            if let player = player, timeObserver == nil {
                let interval = CMTime(seconds: 0.25, preferredTimescale: 600)
                timeObserver = player.addPeriodicTimeObserver(forInterval: interval, queue: .main) { time in
                    currentSec = time.seconds
                    if loopEnabled, let a = loopA, let b = loopB, time.seconds >= b {
                        player.seek(to: CMTime(seconds: a, preferredTimescale: 600))
                        player.rate = speed
                    }
                }
            }
        }
        .onDisappear {
            if let player = player, let token = timeObserver {
                player.removeTimeObserver(token)
            }
            player?.pause()
        }
    }
}

struct ActivityView: UIViewControllerRepresentable {
    let items: [Any]
    func makeUIViewController(context: Context) -> UIActivityViewController {
        UIActivityViewController(activityItems: items, applicationActivities: nil)
    }
    func updateUIViewController(_ uiViewController: UIActivityViewController, context: Context) {}
}

// MARK: - Thumbnails

func makeThumbnail(for url: URL) async -> UIImage? {
    let asset = AVURLAsset(url: url)
    let generator = AVAssetImageGenerator(asset: asset)
    generator.appliesPreferredTrackTransform = true
    generator.maximumSize = CGSize(width: 320, height: 320)
    let time = CMTime(seconds: 1, preferredTimescale: 600)
    return await withCheckedContinuation { (cont: CheckedContinuation<UIImage?, Never>) in
        generator.generateCGImagesAsynchronously(forTimes: [NSValue(time: time)]) { _, image, _, _, _ in
            cont.resume(returning: image.map { UIImage(cgImage: $0) })
        }
    }
}

struct LibraryRow: View {
    let item: LibraryItem
    var onPlay: () -> Void
    var onEdit: () -> Void
    @State private var thumb: UIImage? = nil
    @State private var showShare = false
    @State private var confirmDelete = false
    @Binding var items: [LibraryItem]

    var body: some View {
        HStack(spacing: 12) {
            Group {
                if item.isAudio {
                    ZStack {
                        Color.gray.opacity(0.25)
                        Image(systemName: "music.note")
                            .font(.title)
                            .foregroundColor(.secondary)
                    }
                } else if let thumb = thumb {
                    Image(uiImage: thumb).resizable().scaledToFill()
                } else {
                    Color.gray.opacity(0.25)
                }
            }
            .frame(width: 92, height: 92)
            .clipped()
            .cornerRadius(10)

            VStack(alignment: .leading, spacing: 4) {
                Text(item.name).font(.headline).lineLimit(2)
                Text("\(formatSize(item.sizeBytes))")
                    .font(.caption).foregroundColor(.secondary)
                HStack(spacing: 8) {
                    Button(action: onPlay) {
                        Label("Play", systemImage: "play.circle.fill")
                    }
                    if !item.isAudio {
                        Button(action: onEdit) {
                            Label("Edit", systemImage: "slider.horizontal.3")
                        }
                    }
                    Button(action: { showShare = true }) {
                        Label("Share", systemImage: "square.and.arrow.up")
                    }
                    Button(role: .destructive, action: { confirmDelete = true }) {
                        Label("Delete", systemImage: "trash")
                    }
                }
                .font(.subheadline)
            }
            Spacer()
        }
        .padding(10)
        .background(Color(.secondarySystemBackground))
        .cornerRadius(12)
        .task {
            if !item.isAudio { thumb = await makeThumbnail(for: item.url) }
        }
        .sheet(isPresented: $showShare) {
            ActivityView(items: [item.url])
        }
        .alert("Delete file?", isPresented: $confirmDelete) {
            Button("Cancel", role: .cancel) {}
            Button("Delete", role: .destructive) {
                try? FileManager.default.removeItem(at: item.url)
                items.removeAll { $0.id == item.id }
            }
        } message: {
            Text("\u{201C}\(item.name)\u{201D} will be permanently deleted from your phone.")
        }
    }
}

// MARK: - Screens

struct DownloadView: View {
    @ObservedObject var store: HistoryStore
    @State private var urlText = ""
    @State private var info: VideoInfo? = nil
    @State private var selectedID: String? = nil
    @State private var fetching = false
    @State private var downloading = false
    @State private var includeSound = true
    @State private var statusText = ""
    @State private var errorText: String? = nil

    var detected: Platform { Router.detect(urlText) }

    func fetchInfo() {
        let u = urlText.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !u.isEmpty else { errorText = "Paste a video link first"; return }
        fetching = true
        errorText = nil
        info = nil
        Task { @MainActor in
            do {
                let result = try await Router.extract(u)
                info = result
                selectedID = result.formats.first?.id
            } catch {
                errorText = (error as? LocalizedError)?.errorDescription ?? error.localizedDescription
            }
            fetching = false
        }
    }

    func startDownload() {
        guard let info = info,
              let format = info.formats.first(where: { $0.id == selectedID }) ?? info.formats.first else { return }
        downloading = true
        errorText = nil
        statusText = "Starting download…"
        Task { @MainActor in
            do {
                let (fileName, destURL) = try await Downloader.download(info: info, format: format, includeSound: includeSound) { msg in
                    Task { @MainActor in statusText = msg }
                }
                store.add(HistoryEntry(
                    id: UUID().uuidString, platform: info.platform.rawValue, title: info.title,
                    sourceURL: info.sourceURL, formatLabel: "\(format.label) • \(format.kind)",
                    fileName: fileName, filePath: destURL.path,
                    thumbnailURL: info.thumbnailURL, downloadedAt: Date().timeIntervalSince1970))
                statusText = "Saved to SnapVault folder\n\(fileName)"
            } catch {
                errorText = (error as? LocalizedError)?.errorDescription ?? error.localizedDescription
                statusText = ""
            }
            downloading = false
        }
    }

    var body: some View {
        NavigationView {
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    Text("Download video").font(.title2).bold()
                    Text("Paste a YouTube, TikTok or Facebook link, pick a quality, and save it to your Files (SnapVault folder).")
                        .font(.subheadline).foregroundColor(.secondary)

                    TextField("Video link", text: $urlText)
                        .textFieldStyle(.roundedBorder)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled()

                    HStack {
                        Button("Paste") {
                            if let s = UIPasteboard.general.string, !s.isEmpty { urlText = s }
                        }
                        .buttonStyle(.bordered)
                        Button("Clear") { urlText = ""; info = nil; errorText = nil; selectedID = nil }
                            .buttonStyle(.bordered)
                            .disabled(urlText.isEmpty)
                        if detected != .unknown {
                            Text("Detected: \(detected.rawValue)")
                                .font(.subheadline).foregroundColor(.accentColor)
                        }
                    }

                    Button(action: fetchInfo) {
                        HStack {
                            if fetching { ProgressView() }
                            Text(fetching ? "Fetching video info…" : "Fetch video")
                        }
                        .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(fetching || urlText.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)

                    if let errorText = errorText {
                        Text(errorText)
                            .font(.subheadline)
                            .foregroundColor(.red)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(12)
                            .background(Color.red.opacity(0.12))
                            .cornerRadius(10)
                    }

                    if downloading || !statusText.isEmpty {
                        VStack(alignment: .leading, spacing: 8) {
                            if let title = info?.title {
                                Text(title).font(.headline).lineLimit(2)
                            }
                            if downloading { ProgressView().progressViewStyle(.circular) }
                            if !statusText.isEmpty {
                                Text(statusText).font(.subheadline)
                            }
                        }
                        .padding(12)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(Color(.secondarySystemBackground))
                        .cornerRadius(12)
                    }

                    if let info = info {
                        VStack(alignment: .leading, spacing: 8) {
                            if let thumb = info.thumbnailURL, let tURL = URL(string: thumb) {
                                AsyncImage(url: tURL) { image in
                                    image.resizable().scaledToFill()
                                } placeholder: {
                                    Color.gray.opacity(0.25)
                                }
                                .frame(height: 200)
                                .clipped()
                                .cornerRadius(12)
                            }
                            Text(info.title).font(.headline).lineLimit(3)
                            let meta = [info.platform.rawValue, info.author, formatDuration(info.durationSeconds)]
                                .compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " • ")
                            if !meta.isEmpty {
                                Text(meta).font(.caption).foregroundColor(.secondary)
                            }
                            Text(info.sourceURL).font(.caption).foregroundColor(.secondary).lineLimit(1)
                        }
                        .padding(12)
                        .frame(maxWidth: .infinity, alignment: .leading)
                        .background(Color(.secondarySystemBackground))
                        .cornerRadius(12)

                        Text("Choose quality").font(.headline)
                        Toggle(isOn: $includeSound) {
                            VStack(alignment: .leading) {
                                Text("Include sound")
                                Text(includeSound ? "Videos keep their audio track" : "Download silent video only")
                                    .font(.caption).foregroundColor(.secondary)
                            }
                        }
                        .onChange(of: includeSound) { newValue in
                            if !newValue, let sel = info.formats.first(where: { $0.id == selectedID }), sel.kind == "Audio" {
                                selectedID = info.formats.first(where: { $0.kind != "Audio" })?.id
                            }
                        }
                        ForEach(info.formats) { format in
                            let selected = selectedID == format.id
                            Button(action: {
                                if includeSound || format.kind != "Audio" { selectedID = format.id }
                            }) {
                                HStack(spacing: 10) {
                                    Image(systemName: selected ? "largecircle.fill.circle" : "circle")
                                        .foregroundColor(.accentColor)
                                    VStack(alignment: .leading, spacing: 2) {
                                        Text(format.label).font(.headline).foregroundColor(.primary)
                                        Text("\(format.kind) • \(format.container.uppercased()) • \(formatSize(format.sizeBytes))")
                                            .font(.caption).foregroundColor(.secondary)
                                    }
                                    Spacer()
                                    Text(format.kind)
                                        .font(.caption2)
                                        .padding(.horizontal, 8).padding(.vertical, 4)
                                        .background(Color.accentColor.opacity(0.15))
                                        .cornerRadius(8)
                                }
                                .padding(10)
                                .frame(maxWidth: .infinity, alignment: .leading)
                                .background(selected ? Color.accentColor.opacity(0.15) : Color(.secondarySystemBackground))
                                .cornerRadius(12)
                            }
                            .buttonStyle(.plain)
                        }

                        Button(action: startDownload) {
                            Text(downloading ? "Downloading…" : "Download selected quality")
                                .frame(maxWidth: .infinity)
                        }
                        .buttonStyle(.borderedProminent)
                        .disabled(downloading)
                    }
                }
                .padding(16)
            }
            .navigationTitle("SnapVault")
        }
    }
}

struct LibraryView: View {
    var onPlay: (LibraryItem) -> Void
    @State private var items: [LibraryItem] = []
    @State private var loading = true
    @State private var editingItem: LibraryItem? = nil

    func reload() {
        loading = true
        Task { @MainActor in
            items = loadLibraryItems()
            loading = false
        }
    }

    func loadLibraryItems() -> [LibraryItem] {
        let dir = Downloader.libraryDirectory()
        let fm = FileManager.default
        guard let names = try? fm.contentsOfDirectory(atPath: dir.path) else { return [] }
        var result: [LibraryItem] = []
        for name in names {
            let path = dir.appendingPathComponent(name).path
            let attrs = try? fm.attributesOfItem(atPath: path)
            let size = (attrs?[.size] as? NSNumber)?.int64Value ?? 0
            let ext = (name as NSString).pathExtension.lowercased()
            let isAudio = ["m4a", "mp3", "aac", "wav"].contains(ext)
            result.append(LibraryItem(filePath: path, name: name, sizeBytes: size, isAudio: isAudio))
        }
        return result.sorted(by: { $0.name.lowercased() < $1.name.lowercased() })
    }

    var body: some View {
        NavigationView {
            Group {
                if loading {
                    ProgressView().frame(maxWidth: .infinity, maxHeight: .infinity)
                } else if items.isEmpty {
                    VStack(alignment: .leading, spacing: 8) {
                        Text("Nothing saved yet").font(.headline)
                        Text("Download a video from the Download tab and it will show up here.")
                            .font(.subheadline).foregroundColor(.secondary)
                        Spacer()
                    }
                    .padding(16)
                    .frame(maxWidth: .infinity, alignment: .leading)
                } else {
                    List {
                        ForEach(items) { item in
                            LibraryRow(item: item, onPlay: {
                                if item.isAudio {
                                    let shareVC = UIActivityViewController(activityItems: [item.url], applicationActivities: nil)
                                    if let scene = UIApplication.shared.connectedScenes.first as? UIWindowScene,
                                       let root = scene.windows.first?.rootViewController {
                                        root.present(shareVC, animated: true)
                                    }
                                } else {
                                    onPlay(item)
                                }
                            }, onEdit: { editingItem = item }, items: $items)
                            .listRowSeparator(.hidden)
                            .listRowInsets(EdgeInsets(top: 5, leading: 16, bottom: 5, trailing: 16))
                        }
                    }
                    .listStyle(.plain)
                }
            }
            .navigationTitle("Library")
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    Button("Refresh") { reload() }
                }
            }
            .onAppear { reload() }
            .sheet(item: $editingItem) { item in
                EditorView(item: item, audioItems: items.filter { $0.isAudio }) { editingItem = nil }
            }
        }
    }
}

struct EditorView: View {
    let item: LibraryItem
    let audioItems: [LibraryItem]
    var onClose: () -> Void
    @State private var player: AVPlayer? = nil
    @State private var durationSec: Double = 0
    @State private var trimStart: Double = 0
    @State private var trimEnd: Double = 0
    @State private var segments: [(start: Double, end: Double)] = []
    @State private var selectedSegment = 0
    @State private var origGain: Float = 1
    @State private var voiceGain: Float = 1
    @State private var voiceURL: URL? = nil
    @State private var voiceOffset: Double = 0
    @State private var musicURL: URL? = nil
    @State private var musicName: String? = nil
    @State private var musicOffset: Double = 0
    @State private var recording = false
    @State private var recorder: AVAudioRecorder? = nil
    @State private var statusText = ""
    @State private var exporting = false
    @State private var showMusicPicker = false
    @State private var isPlaying = false

    func togglePlay() {
        guard let player = player else { return }
        if isPlaying {
            player.pause()
            isPlaying = false
        } else {
            player.play()
            isPlaying = true
        }
    }

    func beginRecording() {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent("voice-\(UUID().uuidString).m4a")
        let settings: [String: Any] = [
            AVFormatIDKey: Int(kAudioFormatMPEG4AAC),
            AVSampleRateKey: 44100,
            AVNumberOfChannelsKey: 1,
            AVEncoderAudioQualityKey: AVAudioQuality.medium.rawValue
        ]
        do {
            try AVAudioSession.sharedInstance().setCategory(.playAndRecord, mode: .default)
            try AVAudioSession.sharedInstance().setActive(true)
            let rec = try AVAudioRecorder(url: url, settings: settings)
            rec.record()
            recorder = rec
            voiceURL = url
            voiceOffset = player?.currentTime().seconds ?? 0
            recording = true
        } catch {
            statusText = "Could not start recording: \(error.localizedDescription)"
        }
    }

    func stopRecording() {
        recorder?.stop()
        recorder = nil
        recording = false
    }

    func startExport() {
        guard !exporting else { return }
        exporting = true
        statusText = "Preparing…"
        Task {
            do {
                _ = try await Downloader.exportEdited(
                    sourceURL: item.url,
                    baseName: (item.name as NSString).deletingPathExtension,
                    trimStart: trimStart,
                    trimEnd: trimEnd > 0 ? trimEnd : durationSec,
                    voiceURL: voiceURL,
                    voiceOffset: voiceOffset,
                    musicURL: musicURL,
                    musicOffset: musicOffset,
                    origGain: origGain,
                    voiceGain: voiceGain,
                    segments: segments
                )
                statusText = "Saved edited video to SnapVault folder"
            } catch {
                statusText = "Export failed: \(error.localizedDescription)"
            }
            exporting = false
        }
    }

    var body: some View {
        NavigationView {
            ScrollView {
                VStack(alignment: .leading, spacing: 16) {
                    if let player = player {
                        VideoPlayer(player: player)
                            .frame(height: 240)
                            .clipped()
                            .cornerRadius(12)
                    }
                    HStack {
                        Button(action: togglePlay) {
                            Image(systemName: isPlaying ? "pause.circle.fill" : "play.circle.fill")
                                .font(.largeTitle)
                        }
                        Text("\(formatDuration(Int(trimStart))) – \(formatDuration(Int(trimEnd > 0 ? trimEnd : durationSec))) of \(formatDuration(Int(durationSec)))")
                            .font(.subheadline).foregroundColor(.secondary)
                    }
                    Text("Trim").font(.headline)
                    Slider(value: $trimStart, in: 0...max(1, durationSec))
                        .onChange(of: trimStart) { _ in
                            if segments.indices.contains(selectedSegment) {
                                segments[selectedSegment] = (trimStart, trimEnd)
                            }
                        }
                    Slider(value: $trimEnd, in: 0...max(1, durationSec))
                        .onChange(of: trimEnd) { _ in
                            if segments.indices.contains(selectedSegment) {
                                segments[selectedSegment] = (trimStart, trimEnd)
                            }
                        }
                    Text("Clips (segments)").font(.headline)
                    HStack {
                        Button("Split at playhead") {
                            guard segments.indices.contains(selectedSegment), let player = player else { return }
                            let t = player.currentTime().seconds
                            let seg = segments[selectedSegment]
                            guard t > seg.start + 0.3, t < seg.end - 0.3 else { return }
                            segments[selectedSegment] = (seg.start, t)
                            segments.insert((t, seg.end), at: selectedSegment + 1)
                            selectedSegment += 1
                            trimStart = segments[selectedSegment].start
                            trimEnd = segments[selectedSegment].end
                        }
                        Button("Delete clip") {
                            guard segments.count > 1 else { return }
                            segments.remove(at: selectedSegment)
                            selectedSegment = min(selectedSegment, segments.count - 1)
                            trimStart = segments[selectedSegment].start
                            trimEnd = segments[selectedSegment].end
                        }
                    }
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack {
                            ForEach(segments.indices, id: \.self) { idx in
                                Button("#\(idx + 1) \(formatDuration(Int(segments[idx].start)))–\(formatDuration(Int(segments[idx].end)))") {
                                    selectedSegment = idx
                                    trimStart = segments[idx].start
                                    trimEnd = segments[idx].end
                                }
                                .buttonStyle(.bordered)
                                .tint(idx == selectedSegment ? .accentColor : .gray)
                            }
                        }
                    }
                    Text("Original volume \(Int(origGain * 100))%")
                    Slider(value: $origGain, in: 0...1)
                    Text("Your voice \(Int(voiceGain * 100))%")
                    Slider(value: $voiceGain, in: 0...1).disabled(voiceURL == nil)
                    Divider()
                    Text("Voice-over").font(.headline)
                    if let voiceURL = voiceURL {
                        HStack {
                            Text("Voice take @ \(formatDuration(Int(voiceOffset)))")
                            Spacer()
                            Button("Remove") { self.voiceURL = nil }
                        }
                    }
                    if recording {
                        Button("Stop recording", role: .destructive) { stopRecording() }
                    } else {
                        Button("Record voice-over") {
                            AVAudioSession.sharedInstance().requestRecordPermission { granted in
                                DispatchQueue.main.async {
                                    if granted {
                                        beginRecording()
                                    } else {
                                        statusText = "Microphone permission denied"
                                    }
                                }
                            }
                        }
                    }
                    Divider()
                    Text("Background music").font(.headline)
                    if musicURL != nil {
                        HStack {
                            Text("\(musicName ?? "Music") @ \(formatDuration(Int(musicOffset)))")
                            Spacer()
                            Button("Remove") {
                                musicURL = nil
                                musicName = nil
                            }
                        }
                    }
                    Button("Add music from Library") { showMusicPicker = true }
                    if !statusText.isEmpty {
                        Text(statusText).font(.subheadline)
                    }
                    if exporting { ProgressView() }
                    Button(action: startExport) {
                        Text(exporting ? "Exporting…" : "Export edited video")
                            .frame(maxWidth: .infinity)
                    }
                    .buttonStyle(.borderedProminent)
                    .disabled(exporting)
                }
                .padding()
            }
            .navigationTitle("Edit video")
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("Close") { onClose() }
                }
            }
            .task {
                let asset = AVURLAsset(url: item.url)
                let d = asset.duration.seconds
                if d.isFinite {
                    durationSec = d
                    if trimEnd == 0 { trimEnd = d }
                    if segments.isEmpty { segments = [(0, d)] }
                }
                if player == nil {
                    player = AVPlayer(url: item.url)
                }
            }
            .onDisappear {
                player?.pause()
                if recording { recorder?.stop() }
            }
            .sheet(isPresented: $showMusicPicker) {
                NavigationView {
                    List(audioItems) { choice in
                        Button(choice.name) {
                            musicURL = choice.url
                            musicName = choice.name
                            musicOffset = player?.currentTime().seconds ?? 0
                            showMusicPicker = false
                        }
                    }
                    .navigationTitle("Add music")
                }
            }
        }
    }
}

struct HistoryView: View {
    @ObservedObject var store: HistoryStore
    var onPlay: (URL, String) -> Void
    @State private var confirmClear = false

    var body: some View {
        NavigationView {
            Group {
                if store.entries.isEmpty {
                    VStack(alignment: .leading, spacing: 8) {
                        Text("No downloads yet").font(.headline)
                        Text("Videos you download will appear here.")
                            .font(.subheadline).foregroundColor(.secondary)
                        Spacer()
                    }
                    .padding(16)
                    .frame(maxWidth: .infinity, alignment: .leading)
                } else {
                    List {
                        ForEach(store.entries) { entry in
                            HStack(spacing: 12) {
                                AsyncImage(url: entry.thumbnailURL.flatMap { URL(string: $0) }) { image in
                                    image.resizable().scaledToFill()
                                } placeholder: {
                                    Color.gray.opacity(0.25)
                                }
                                .frame(width: 92, height: 64)
                                .clipped()
                                .cornerRadius(10)

                                VStack(alignment: .leading, spacing: 3) {
                                    Text(entry.title).font(.headline).lineLimit(2)
                                    Text("\(entry.platform) • \(entry.formatLabel)")
                                        .font(.caption).foregroundColor(.accentColor)
                                    Text(Date(timeIntervalSince1970: entry.downloadedAt), style: .date)
                                        .font(.caption).foregroundColor(.secondary)
                                    Text(entry.fileName)
                                        .font(.caption).foregroundColor(.secondary).lineLimit(1)
                                    HStack(spacing: 16) {
                                        if let path = entry.filePath, !entry.formatLabel.contains("Audio only") {
                                            Button("Play") { onPlay(URL(fileURLWithPath: path), entry.title) }
                                        }
                                        Button(role: .destructive, action: { store.delete(id: entry.id) }) {
                                            Text("Remove")
                                        }
                                    }
                                    .font(.subheadline)
                                }
                            }
                            .padding(.vertical, 4)
                        }
                    }
                    .listStyle(.plain)
                }
            }
            .navigationTitle("History")
            .toolbar {
                ToolbarItem(placement: .navigationBarTrailing) {
                    if !store.entries.isEmpty {
                        Button("Clear all", role: .destructive) { confirmClear = true }
                    }
                }
            }
            .alert("Clear history?", isPresented: $confirmClear) {
                Button("Cancel", role: .cancel) {}
                Button("Clear", role: .destructive) { store.clear() }
            } message: {
                Text("This removes the download list from the app. Files in the SnapVault folder are not deleted.")
            }
        }
    }
}

struct SettingsView: View {
    @AppStorage("themeMode") private var themeMode: String = "SYSTEM"
    @State private var userCountText: String = "—"
    private var version: String {
        Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "1.2.0"
    }
    var body: some View {
        NavigationView {
            Form {
                Section(header: Text("About")) {
                    HStack { Text("App"); Spacer(); Text("SnapVault").foregroundColor(.secondary) }
                    HStack { Text("Version"); Spacer(); Text(version).foregroundColor(.secondary) }
                    HStack { Text("Owner"); Spacer(); Text("SEEKER OF TRUTH").foregroundColor(.secondary) }
                    Text("SnapVault is a video downloader and voice-actor toolkit: download YouTube, TikTok and Facebook videos, practice lines, record voice-over, trim and export clips — all on-device, no account needed.")
                        .font(.footnote).foregroundColor(.secondary)
                    if let url = URL(string: "https://github.com/wegalad-netizen/snapvault") {
                        Link("GitHub", destination: url)
                    }
                    if let url = URL(string: "https://github.com/wegalad-netizen/snapvault/releases") {
                        Link("Releases", destination: url)
                    }
                }
                Section(header: Text("Stats")) {
                    HStack { Text("Users"); Spacer(); Text(userCountText).foregroundColor(.secondary) }
                    Text("Unique installs (anonymous, first launch only — no account or personal data).")
                        .font(.footnote).foregroundColor(.secondary)
                }
                Section(header: Text("Appearance"), footer: Text("System follows your iPhone Dark Mode setting.")) {
                    Picker("Theme", selection: $themeMode) {
                        Text("System Default").tag("SYSTEM")
                        Text("Light").tag("LIGHT")
                        Text("Dark").tag("DARK")
                    }
                    .pickerStyle(.inline)
                }
                Section(header: Text("Updates")) {
                    HStack { Text("App version"); Spacer(); Text(version).foregroundColor(.secondary) }
                    Text("iOS apps are updated through the store or sideload source you installed SnapVault from — there is no self-update on iPhone, unlike Android.")
                        .font(.footnote).foregroundColor(.secondary)
                    if let url = URL(string: "https://github.com/wegalad-netizen/snapvault/releases") {
                        Link("SnapVault Releases on GitHub", destination: url)
                    }
                }
                Section(header: Text("About downloads")) {
                    Text("Owner: SEEKER OF TRUTH").fontWeight(.semibold)
                    Text("• No account needed — just paste a link.")
                    Text("• YouTube, TikTok and Facebook links are supported.")
                    Text("• Files are saved in the SnapVault folder and visible in the Files app.")
                    Text("• Only download content you have the right to save.")
                }
            }
            .navigationTitle("Settings")
            .task {
                if let url = URL(string: "https://abacus.jasoncameron.dev/info/snapvault/users"),
                   let (data, _) = try? await URLSession.shared.data(from: url),
                   let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                   let v = obj["value"] as? NSNumber {
                    userCountText = "\(v.intValue)"
                }
            }
        }
    }
}

struct ContentView: View {
    @StateObject private var store = HistoryStore()
    @AppStorage("themeMode") private var themeMode: String = "SYSTEM"
    @State private var playingURL: URL? = nil
    @State private var playingTitle: String = ""
    @State private var showPlayer = false

    var body: some View {
        TabView {
            DownloadView(store: store)
                .tabItem { Label("Download", systemImage: "arrow.down.circle.fill") }
            LibraryView(onPlay: { item in
                playingURL = item.url
                playingTitle = item.name
                showPlayer = true
            })
            .tabItem { Label("Library", systemImage: "video.rectangle.fill") }
            HistoryView(store: store, onPlay: { url, title in
                playingURL = url
                playingTitle = title
                showPlayer = true
            })
            .tabItem { Label("History", systemImage: "clock.fill") }
            SettingsView()
                .tabItem { Label("Settings", systemImage: "gearshape.fill") }
        }
        .preferredColorScheme(themeMode == "DARK" ? .dark : (themeMode == "LIGHT" ? .light : nil))
        .task {
            // Anonymous install counter: hit once per install, then only read.
            if !UserDefaults.standard.bool(forKey: "userCountRegistered"),
               let url = URL(string: "https://abacus.jasoncameron.dev/hit/snapvault/users"),
               (try? await URLSession.shared.data(from: url)) != nil {
                UserDefaults.standard.set(true, forKey: "userCountRegistered")
            }
        }
        .sheet(isPresented: $showPlayer) {
            if let url = playingURL {
                PlayerScreen(url: url, title: playingTitle)
            }
        }
    }
}

class SnapVaultAppDelegate: NSObject, UIApplicationDelegate {
    func application(
        _ application: UIApplication,
        handleEventsForBackgroundURLSession identifier: String,
        completionHandler: @escaping () -> Void
    ) {
        BackgroundDownloadManager.shared.backgroundCompletionHandler = completionHandler
        BackgroundDownloadManager.shared.ensureSession()
        BackgroundDownloadManager.shared.callBackgroundCompletionIfIdle()
    }
}

@main
struct SnapVaultApp: App {
    @UIApplicationDelegateAdaptor(SnapVaultAppDelegate.self) var appDelegate
    var body: some Scene {
        WindowGroup {
            ContentView()
        }
    }
}

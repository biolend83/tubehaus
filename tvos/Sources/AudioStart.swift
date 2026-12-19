import Foundation

/// Which audio track a video starts in when its "original" is mostly silence (as the Android app does since #581).
/// Some music uploads have 2-3 s of sound in every 10 s in their "original" (marked Võro or Afar) and all of it in
/// their dubs, the same in every language; YouTube's own page starts them in a dub.
enum AudioStart {
    /// one of a video's audio files, as far as choosing the track it starts in goes
    struct File {
        var track: String       // "de.3"
        var url: String
        var opus: Bool
        var itag: Int
        var size: Int

        /// "de", "en-US"
        var lang: String { String(track.split(separator: ".").first ?? "") }

        /// what YouTube says the track is: "original", "dubbed", "dubbed-auto"... From the stream address's xtags,
        /// readable ("acont=dubbed:lang=de") or in base64 (a SABR address's, as the TubeHaus server reads them)
        var tag: String? {
            if let m = url.firstMatch(of: #/(?i)acont(?:=|%3D)([a-z-]+)/#) { return m.1.lowercased() }
            guard let raw = URLComponents(string: url)?.queryItems?.first(where: { $0.name == "xtags" })?.value
            else { return nil }
            return AudioStart.xtags(raw)["acont"]?.lowercased()
        }
    }

    /// a mostly silent original's language, and the languages of the dubs to start in instead, best first
    struct Choice: Equatable {
        var original: String
        var dubs: [String]
    }

    /// What to start in when a video's "original" is mostly silence; nil to start in the original. Opus spends next
    /// to nothing on silence, so such an original's Opus file is under 0.6 times a dub's (usual ones are 0.85 to 1.33
    /// times); AAC files are as big whatever is in them. The uploader's dub in `lang`, else in English, else the
    /// others in their order; never an automatic dub, which is made from the original.
    static func choice(_ files: [File], lang: String) -> Choice? {
        // no tags at all: the track's id says it, ".4" the original, ".3" the uploader's dub
        let tagged = files.contains { $0.tag != nil }
        func kind(_ f: File) -> String? {
            if tagged { return f.tag }
            switch f.track.split(separator: ".").last {
            case "4": return "original"
            case "3": return "dubbed"
            default: return nil
            }
        }
        let dubs = files.filter { kind($0) == "dubbed" && !$0.lang.isEmpty }
        let silent = files.first { o in
            kind(o) == "original" && o.opus && o.size > 0
                && dubs.contains { $0.itag == o.itag && Double(o.size) < 0.6 * Double($0.size) }
        }
        guard let silent else { return nil }
        func base(_ l: String) -> Substring { l.lowercased().split(separator: "-").first ?? "" }
        func dub(_ l: String) -> File? {
            dubs.first { $0.lang.lowercased() == l.lowercased() } ?? dubs.first { base($0.lang) == base(l) }
        }
        var out: [String] = []
        for l in [dub(lang), dub("en")].compactMap({ $0?.lang }) + dubs.map(\.lang) where !out.contains(l) {
            out.append(l)
        }
        return Choice(original: silent.lang, dubs: out)
    }

    /// Which of the player's audio options (their languages, in its list's order) to start in for `c`, by index; nil
    /// when the list has none of the dubs. Every dub's exact language is looked for before a regional one ("en" for
    /// "en-GB"), so a dub of another region (perhaps an automatic one: the player's list doesn't say) doesn't win over
    /// an uploader's dub further down. Never the silent original: `original` (its index, when the list names it so),
    /// else any option in its language.
    static func option(_ langs: [String?], original: Int?, _ c: Choice) -> Int? {
        func base(_ l: String) -> Substring { l.split(separator: "-").first ?? "" }
        let orig = c.original.lowercased()
        let ok = langs.indices.compactMap { i -> (Int, String)? in
            guard let l = langs[i]?.lowercased(), i != original, original != nil || l != orig else { return nil }
            return (i, l)
        }
        let want = c.dubs.map { $0.lowercased() }
        for d in want { if let (i, _) = ok.first(where: { $0.1 == d }) { return i } }
        for d in want { if let (i, _) = ok.first(where: { base($0.1) == base(d) }) { return i } }
        return nil
    }

    /// a format's base64 xtags (url-safe; protobuf: repeated { 1: key, 2: value }) as a dictionary
    static func xtags(_ b64: String) -> [String: String] {
        var s = b64.replacingOccurrences(of: "-", with: "+").replacingOccurrences(of: "_", with: "/")
        while s.count % 4 != 0 { s += "=" }
        guard let d = Data(base64Encoded: s) else { return [:] }
        let b = [UInt8](d)
        func varint(_ i: inout Int) -> Int? {
            var r = 0, shift = 0
            while i < b.count, shift < 63 {
                let c = b[i]
                i += 1
                r |= Int(c & 0x7f) << shift
                if c < 0x80 { return r }
                shift += 7
            }
            return nil
        }
        var out: [String: String] = [:]
        var i = 0
        while i < b.count {
            guard let tag = varint(&i), tag & 7 == 2, let n = varint(&i), n >= 0, i + n <= b.count else { break }
            let end = i + n
            var j = i
            var kv: [Int: String] = [:]
            while j < end {
                guard let t = varint(&j), t & 7 == 2, let m = varint(&j), m >= 0, j + m <= end else { break }
                kv[t >> 3] = String(decoding: b[j..<j + m], as: UTF8.self)
                j += m
            }
            i = end
            if let k = kv[1] { out[k] = kv[2] ?? "" }
        }
        return out
    }
}

import AVFoundation
import SwiftUI
import Foundation
import Observation

/// A TubeHaus server, when one is connected (Settings → TubeHaus server), as the other apps do it:
/// the library is the same as on the server and every other device (subscriptions, history and where
/// each video stopped, Watch later, likes), videos play through the server (its own HLS, so the TV's
/// address never meets YouTube's bot check), and the Music tab uses the server's music search,
/// albums, artists and lyrics. The address and login are each person's own (People.swift).
@MainActor
@Observable
final class Server {
    static let shared = Server()

    /// "https://tube.example.com", "" when none is connected
    private(set) var base = ""
    private(set) var user = ""
    @ObservationIgnored private(set) var pass = ""
    /// signed in with a code (`signIn`): this TV's own sign-in on the server, in place of a user name and password
    @ObservationIgnored private(set) var token = ""
    /// nil fine, else why the last sync failed: "login", "network", "notTubeHaus", "public"
    private(set) var problem: String?
    private(set) var syncedAt: Date?
    /// the server's release ("2.10.0"), from its health answer; nil until it's been asked, or when it doesn't say
    private(set) var version: String?

    var connected: Bool { !base.isEmpty }

    @ObservationIgnored private var store: UserDefaults { Library.shared.defaults }
    /// whose changes are being sent: one flush per person, so a hanging server of the last person doesn't hold up
    /// the next one's, and coming back to someone never sends their first change twice
    @ObservationIgnored private var flushing: Set<String> = []
    /// counts reloads: an answer to a request made before the last one was for another person (or server)
    @ObservationIgnored private var run = 0

    private init() { reload() }

    /// the person using the TV changed: their server (or none)
    func reload() {
        run += 1
        base = store.string(forKey: "server") ?? ""
        user = store.string(forKey: "serverUser") ?? ""
        pass = store.string(forKey: "serverPass") ?? ""
        token = store.string(forKey: "serverToken") ?? ""
        problem = nil
        syncedAt = nil
        version = nil
    }

    /// asks the server which release it runs (Settings → About shows it); it may have been updated since
    func checkVersion() async {
        let mine = run
        guard connected,
              let d = try? await request("/api/p/health"), run == mine,
              let h = try? JSONSerialization.jsonObject(with: d) as? [String: Any] else { return }
        version = (h["version"] as? String).flatMap { $0.isEmpty ? nil : $0 }
    }

    // MARK: talking to it

    var authHeader: String? {
        if !token.isEmpty { return "Bearer " + token }
        return user.isEmpty ? nil : "Basic " + Data("\(user):\(pass)".utf8).base64EncodedString()
    }

    private func request(_ path: String, method: String = "GET", body: Any? = nil, base b: String? = nil, auth: String? = nil) async throws -> Data {
        guard let url = URL(string: (b ?? base) + path) else { throw ServerError.address }
        var r = URLRequest(url: url, timeoutInterval: 30)
        r.httpMethod = method
        r.setValue("application/json", forHTTPHeaderField: "Accept")
        // a server being connected to gets only the login typed for it, never the one of the server in use
        if let a = b == nil ? authHeader : auth { r.setValue(a, forHTTPHeaderField: "Authorization") }
        if let body {
            r.httpBody = try JSONSerialization.data(withJSONObject: body)
            r.setValue("application/json", forHTTPHeaderField: "Content-Type")
        }
        // a phone or TV between networks, or the server getting a fresh WARP address: two more tries
        var last: Error = ServerError.network
        for wait in [0.0, 1.5, 3.0] {
            if wait > 0 { try await Task.sleep(nanoseconds: UInt64(wait * 1e9)) }
            do {
                let (d, resp) = try await URLSession.shared.data(for: r)
                let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
                if code == 401 || code == 403 { throw b == nil && !token.isEmpty ? ServerError.signedOut : ServerError.login }
                // the server's own 404 says why (a members-only or removed video: YouTube's words); any other
                // 404 means no TubeHaus server is there
                if code == 404 { throw Self.reason(d).map(ServerError.said) ?? ServerError.notTubeHaus }
                if (502...504).contains(code) { last = ServerError.network; continue }
                if !(200...299).contains(code) { throw ServerError.http(code) }
                return d
            } catch let e as ServerError {
                throw e
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                last = error
            }
        }
        throw last
    }

    private func json(_ path: String) async throws -> [String: Any] {
        let d = try await request(path)
        guard let o = try JSONSerialization.jsonObject(with: d) as? [String: Any] else { throw ServerError.notTubeHaus }
        return o
    }

    /// the "error" of a JSON answer from the server ({"error": "..."}), nil when it has none, or only the server's
    /// answer for a path it doesn't know ("not found", music's "unknown"): a wrong address or an older server
    private nonisolated static func reason(_ d: Data) -> String? {
        guard let o = (try? JSONSerialization.jsonObject(with: d)) as? [String: Any],
              let e = (o["error"] as? String)?.trimmingCharacters(in: .whitespacesAndNewlines),
              !e.isEmpty, e != "not found", e != "unknown" else { return nil }
        return e
    }

    /// `said`: a 404 with the server's reason, shown as it is; its code stays "notTubeHaus", so connecting
    /// and the sync's problem read the same as before (a change it refuses this way is dropped, see `flush`)
    enum ServerError: Error, LocalizedError {
        case address, login, signedOut, notTubeHaus, network, isPublic, http(Int), said(String)
        var code: String {
            switch self {
            case .address: return "address"
            case .login: return "login"
            case .signedOut: return "signedOut"
            case .notTubeHaus, .said: return "notTubeHaus"
            case .isPublic: return "public"
            default: return "network"
            }
        }
        var errorDescription: String? {
            if case .said(let reason) = self { return reason }
            return Server.say(code)
        }
    }

    nonisolated static func say(_ code: String) -> String {
        switch code {
        case "address": return "That doesn't look like a web address"
        case "login": return "The user name or password is wrong"
        case "signedOut": return "This Apple TV was signed out of the server. Please connect again"
        case "noCode": return "This server has no sign-in with a code: it needs accounts and a newer version"
        case "expired": return "The code has run out. Please try again"
        case "public": return "This is a public instance: it keeps libraries in each browser, so there is nothing to sync"
        case "notTubeHaus": return "No TubeHaus server answered there"
        default: return "Couldn't reach the server"
        }
    }

    /// "tube.example.com" → "https://tube.example.com"
    static func normalize(_ raw: String) -> String? {
        var u = raw.trimmingCharacters(in: .whitespaces)
        while u.hasSuffix("/") { u.removeLast() }
        if u.isEmpty || u.contains(" ") { return nil }
        if !u.hasPrefix("http://") && !u.hasPrefix("https://") { u = "https://" + u }
        guard let c = URLComponents(string: u), c.host?.isEmpty == false else { return nil }
        return u
    }

    // MARK: connecting

    /// checks the server, adds this TV's library to it, then takes the merged library; nil when it worked
    func connect(_ address: String, user u: String, pass p: String) async -> String? {
        guard let b = Self.normalize(address) else { return "address" }
        let auth = u.isEmpty ? nil : "Basic " + Data("\(u):\(p)".utf8).base64EncodedString()
        return await connect(b, auth: auth, login: ["serverUser": u, "serverPass": p], for: run)
    }

    /// signing in with a code, for a server with single sign-on (no password to type) or simply without the remote's
    /// keyboard (#755): `show` gets the page to open on a phone and the code to check there; whoever is signed in on
    /// it presses Allow, and this TV gets a sign-in of its own. As the other apps' "Sign in with the browser"
    func signIn(_ address: String, show: (_ page: String, _ code: String) -> Void) async -> String? {
        guard let b = Self.normalize(address) else { return "address" }
        let mine = run
        func ask(_ path: String, _ body: Any? = nil) async throws -> [String: Any] {
            let d = try await request(path, method: body == nil ? "GET" : "POST", body: body, base: b)
            guard let o = try JSONSerialization.jsonObject(with: d) as? [String: Any] else { throw ServerError.notTubeHaus }
            return o
        }
        do {
            let h = try await ask("/api/p/health")
            guard h["ok"] as? Bool == true else { return "notTubeHaus" }
            guard h["app_sign_in"] as? Bool == true else { return "noCode" }
            let start = try await ask("/api/p/auth/app/start", ["name": "Apple TV"])
            guard let code = start["code"] as? String, let path = start["path"] as? String, !code.isEmpty else { return "noCode" }
            show(b + path, "\(code.prefix(4))-\(code.dropFirst(4))")
            let until = Date().addingTimeInterval(600)
            while Date() < until {
                try await Task.sleep(nanoseconds: 2_500_000_000)
                do {
                    let r = try await ask("/api/p/auth/app/poll?c=\(code)")
                    guard let t = r["token"] as? String, !t.isEmpty else { continue }
                    return await connect(b, auth: "Bearer " + t, login: ["serverToken": t], for: mine)
                } catch ServerError.said, ServerError.notTubeHaus {
                    return "expired"              // refused on the phone, or the ten minutes are over
                } catch let e as ServerError where e.code == "network" {
                    continue                      // out of reach for a moment: the code is still good
                }
            }
            return "expired"
        } catch let e as ServerError {
            return e.code
        } catch {
            return "network"
        }
    }

    private func connect(_ b: String, auth: String?, login: [String: String], for mine: Int) async -> String? {
        do {
            let d = try await request("/api/p/health", base: b, auth: auth)
            guard let h = try JSONSerialization.jsonObject(with: d) as? [String: Any], h["ok"] as? Bool == true else { return "notTubeHaus" }
            if h["public"] as? Bool == true { return "public" }
            // the login is checked by a call that needs it
            _ = try await request("/api/p/yt/export?format=tubehaus", base: b, auth: auth)
        } catch let e as ServerError {
            return e.code
        } catch {
            return "network"
        }
        // someone else uses the TV now (the sheet was left and the person switched while the server answered):
        // this login was entered for the last person, and is saved for no one
        guard run == mine, !Task.isCancelled else { return "network" }
        store.set(b, forKey: "server")
        for k in ["serverUser", "serverPass", "serverToken"] {
            if let v = login[k] { store.set(v, forKey: k) } else { store.removeObject(forKey: k) }
        }
        reload()
        let now = run
        await pushAll()
        guard run == now else { return nil }
        await pull()
        return problem
    }

    func disconnect() {
        for k in ["server", "serverUser", "serverPass", "serverToken", "serverQueue"] { store.removeObject(forKey: k) }
        reload()
    }

    // MARK: the library

    /// the server's library in place of this TV's (it already has everything sent from here)
    func pull() async {
        guard connected else { return }
        let mine = run
        do {
            let d = try await request("/api/p/yt/export?format=tubehaus")
            // someone else uses the TV now: this is the last person's library, not theirs
            guard run == mine else { return }
            guard let o = try JSONSerialization.jsonObject(with: d) as? [String: Any] else { throw ServerError.notTubeHaus }
            // a change made while it was on its way goes first; the next sync brings it back
            if queue.isEmpty { Library.shared.take(server: o) }
            problem = nil
            syncedAt = Date()
        } catch is CancellationError {
        } catch let e as ServerError {
            if run == mine { problem = e.code }
        } catch {
            if run == mine { problem = "network" }
        }
    }

    /// everything on this TV, merged into the server's library (it adds, never removes)
    private func pushAll() async {
        let text = Library.shared.exportJSON()
        do { _ = try await request("/api/p/yt/import", method: "POST", body: ["text": text]) } catch {}
    }

    /// changes the server hasn't taken yet ("/yt/sub" and its body), kept until it has them
    private var queue: [[String: Any]] {
        get { Self.queue(store) }
        set { store.set(newValue, forKey: "serverQueue") }
    }

    private static func queue(_ d: UserDefaults) -> [[String: Any]] {
        (d.array(forKey: "serverQueue") as? [[String: Any]]) ?? []
    }

    /// one change for the server (the endpoints the web version uses); a newer one with the same key replaces it
    nonisolated func send(_ path: String, key: String = "", _ body: [String: Any]) {
        let b = body as NSDictionary
        guard Thread.isMainThread else {
            Task { @MainActor in self.sendNow(path, key: key, b as? [String: Any] ?? [:]) }
            return
        }
        // queued at once: People.switchTo saves where the video stopped just before the person changes, and that
        // goes in the queue of the person who watched it, not the next one's
        MainActor.assumeIsolated { self.sendNow(path, key: key, b as? [String: Any] ?? [:]) }
    }

    private func sendNow(_ path: String, key: String, _ body: [String: Any]) {
        guard connected else { return }
        var q = queue
        if !key.isEmpty { q.removeAll { $0["key"] as? String == key } }
        q.append(["path": path, "key": key, "body": body])
        queue = q
        Task { await flush() }
    }

    /// the changes waiting, one at a time (never two flushes at once, so none is sent twice)
    func flush() async {
        let who = People.current
        guard connected, !flushing.contains(who) else { return }
        flushing.insert(who)
        let mine = run
        await flush(store, mine)
        flushing.remove(who)
        // the person (or the server) changed on the way: the changes waiting now are theirs, and go next
        if run != mine { await flush() }
    }

    /// the queue in `store` (that person's), until a change fails or someone else uses the TV: their server and
    /// login are another's then, and the rest waits for this person's next turn
    private func flush(_ store: UserDefaults, _ mine: Int) async {
        while run == mine, let op = Self.queue(store).first {
            do {
                _ = try await request("/api/p" + (op["path"] as? String ?? ""), method: "POST", body: op["body"] ?? [:])
            } catch ServerError.http(let code) where (400...499).contains(code) && code != 429 {
                // refused (a playlist deleted elsewhere, an older server): dropped rather than blocking the rest
            } catch ServerError.said {
                // the same with the server's reason ("Playlist not found", a 404)
            } catch let e as ServerError {
                if run == mine { problem = e.code }
                return
            } catch {
                if run == mine { problem = "network" }
                return
            }
            // sent (or refused): off the queue it came from, even when someone else uses the TV now. Only that
            // one: a newer one with the same key may have taken its place meanwhile, and still has to go
            var q = Self.queue(store)
            if let i = q.firstIndex(where: { NSDictionary(dictionary: $0).isEqual(to: op) }) { q.remove(at: i) }
            store.set(q, forKey: "serverQueue")
        }
    }

    /// when the app comes to the front and every few minutes
    func sync() async {
        await flush()
        await pull()
    }

    // MARK: playing through the server

    /// the server's HLS of a video (all qualities, the original audio first), and what it knows of it
    func stream(_ id: String) async throws -> StreamInfo {
        let o = try await json("/api/v1/videos/\(id)")
        if let e = o["error"] as? String { throw EngineError(kind: "OTHER", message: e) }
        let live = o["liveNow"] as? Bool ?? false
        let hls: URL?
        if live, let h = o["hlsUrl"] as? String { hls = URL(string: h.hasPrefix("/") ? base + h : h) }
        else { hls = URL(string: base + "/api/p/hls/\(id).m3u8") }
        let caps = (o["captions"] as? [[String: Any]] ?? []).compactMap { c -> Caption? in
            guard let u = c["url"] as? String, !u.isEmpty else { return nil }
            let label = c["label"] as? String ?? ""
            return Caption(lang: c["language_code"] as? String ?? c["languageCode"] as? String ?? "", name: label,
                           url: u.hasPrefix("/") ? base + u : u, auto: label.localizedCaseInsensitiveContains("auto-generated"))
        }
        // its list starts in the original: a mostly silent one is left for a dub here too (its streams as Invidious
        // lists them)
        let files = (o["adaptiveFormats"] as? [[String: Any]] ?? []).compactMap { f -> AudioStart.File? in
            let type = f["type"] as? String ?? ""
            guard type.hasPrefix("audio"), f["isDrc"] as? Bool != true, f["isVb"] as? Bool != true,
                  let track = (f["audioTrack"] as? [String: Any])?["id"] as? String, !track.isEmpty else { return nil }
            return AudioStart.File(track: track, url: f["url"] as? String ?? "", opus: type.contains("opus"),
                                   itag: Int(f["itag"] as? String ?? "") ?? 0,
                                   size: Int(f["clen"] as? String ?? "") ?? 0)
        }
        return StreamInfo(title: o["title"] as? String ?? "", author: o["author"] as? String ?? "",
                          channelId: o["authorId"] as? String ?? "", lengthSec: (o["lengthSeconds"] as? NSNumber)?.intValue ?? 0,
                          views: (o["viewCount"] as? NSNumber)?.intValue ?? 0,
                          description: o["description"] as? String ?? "", keywords: o["keywords"] as? [String] ?? [],
                          live: live, hls: hls, captions: caps,
                          startDub: live ? nil : AudioStart.choice(files, lang: Settings.hl))
    }

    /// what is live now on the subscribed channels, from the server's subscription feed (it reads their Live tabs as
    /// the TV would, #237), each stream dated from when the server first saw it live. nil while it hasn't read
    /// them yet (just started: an empty feed, still being made), so the TV reads them itself meanwhile
    func liveNow() async throws -> [Video]? {
        let o = try await json("/api/p/yt/feed")
        guard let items = o["items"] as? [[String: Any]] else { throw ServerError.notTubeHaus }
        let live = items.compactMap { e -> Video? in
            guard e["live"] as? Bool == true, let id = e["id"] as? String, !id.isEmpty else { return nil }
            var v = Video(id: id, title: e["title"] as? String ?? "", author: e["author"] as? String ?? "",
                          channelId: e["authorId"] as? String ?? "", lengthSec: 0)
            v.publishedAt = (e["published"] as? NSNumber)?.intValue ?? 0
            v.views = (e["views"] as? NSNumber)?.intValue ?? 0
            v.live = true
            return v
        }
        return live.isEmpty && o["updating"] as? Bool == true ? nil : live
    }

    /// the player's item for a URL on the server: its login goes with every request of it
    func asset(_ url: URL) -> AVURLAsset {
        guard connected, url.absoluteString.hasPrefix(base), let a = authHeader else { return AVURLAsset(url: url) }
        return AVURLAsset(url: url, options: ["AVURLAssetHTTPHeaderFieldsKey": ["Authorization": a]])
    }

    /// a caption file from the server (its login with it)
    func data(_ url: URL) async -> Data? {
        var r = URLRequest(url: url, timeoutInterval: 20)
        if url.absoluteString.hasPrefix(base), let a = authHeader { r.setValue(a, forHTTPHeaderField: "Authorization") }
        return try? await URLSession.shared.data(for: r).0
    }

    // MARK: music (the server's YouTube Music: search with the album recordings first, albums, artists, lyrics)

    private func music(_ what: String, _ q: [String: String]) async throws -> [String: Any] {
        var c = URLComponents()
        c.queryItems = (q.merging(["hl": Settings.hl, "region": Settings.gl]) { a, _ in a }).map { URLQueryItem(name: $0.key, value: $0.value) }
        return try await json("/api/p/yt/music/\(what)?" + (c.percentEncodedQuery ?? ""))
    }

    func musicSearch(_ q: String) async throws -> MusicResults {
        let o = try await music("search", ["q": q])
        return MusicResults(artists: Self.cards(o["artists"]), albums: Self.cards(o["albums"]), songs: Self.songs(o["songs"]))
    }

    func musicAlbum(_ id: String) async throws -> MusicPage {
        let o = try await music("album", ["id": id])
        return MusicPage(title: o["title"] as? String ?? "", sub: [o["artist"] as? String, o["sub"] as? String, o["info"] as? String]
                            .compactMap { $0 }.filter { !$0.isEmpty }.joined(separator: " · "),
                         art: o["art"] as? String ?? "", songs: Self.songs(o["songs"]), shelves: [])
    }

    func musicArtist(_ id: String) async throws -> MusicPage {
        let o = try await music("artist", ["id": id])
        let shelves = (o["shelves"] as? [[String: Any]] ?? []).compactMap { s -> (String, [MusicCard])? in
            let items = Self.cards(s["items"])
            return items.isEmpty ? nil : (s["title"] as? String ?? "", items)
        }
        return MusicPage(title: o["name"] as? String ?? o["title"] as? String ?? "", sub: o["audience"] as? String ?? "",
                         art: o["art"] as? String ?? "", songs: Self.songs(o["songs"]), shelves: shelves)
    }

    /// a song's lyrics: [(ms, line)], timed when `synced`
    func lyrics(_ s: Song) async throws -> (synced: Bool, lines: [(Int, String)]) {
        let o = try await music("lyrics", ["v": s.id, "title": s.title, "artist": s.artist, "len": String(s.lengthSec)])
        let lines = (o["lines"] as? [[Any]] ?? []).map { l in ((l.first as? NSNumber)?.intValue ?? 0, l.count > 1 ? (l[1] as? String ?? "") : "") }
        return (o["synced"] as? Bool ?? false, lines)
    }

    private static func cards(_ any: Any?) -> [MusicCard] {
        (any as? [[String: Any]] ?? []).compactMap { c in
            guard let id = c["id"] as? String, !id.isEmpty else { return nil }
            return MusicCard(id: id, title: c["title"] as? String ?? "", sub: c["sub"] as? String ?? "",
                             art: c["art"] as? String ?? "", kind: c["kind"] as? String ?? "")
        }
    }

    private static func songs(_ any: Any?) -> [Song] {
        (any as? [[String: Any]] ?? []).compactMap { s in
            guard let id = s["id"] as? String, !id.isEmpty else { return nil }
            return Song(id: id, title: s["title"] as? String ?? "", artist: s["artist"] as? String ?? "",
                        artistId: s["artistId"] as? String ?? "", album: s["album"] as? String ?? "",
                        albumId: s["albumId"] as? String ?? "", lengthSec: (s["len"] as? NSNumber)?.intValue ?? 0,
                        art: s["art"] as? String ?? "")
        }
    }
}

struct MusicCard: Hashable, Identifiable {
    var id: String
    var title: String
    var sub: String
    var art: String
    /// "album", "artist" or "playlist"
    var kind: String
}

struct Song: Hashable, Identifiable, Codable {
    var id: String
    var title: String
    var artist: String
    var artistId: String = ""
    var album: String = ""
    var albumId: String = ""
    var lengthSec: Int = 0
    var art: String = ""

    /// the square album cover when known, else the video's picture
    var cover: URL? { URL(string: art.isEmpty ? "https://i.ytimg.com/vi/\(id)/hqdefault.jpg" : (art.hasPrefix("//") ? "https:" + art : art)) }
    var video: Video { Video(id: id, title: title, author: artist, channelId: artistId, lengthSec: lengthSec) }
}

struct MusicResults {
    var artists: [MusicCard]
    var albums: [MusicCard]
    var songs: [Song]
}

struct MusicPage {
    var title: String
    var sub: String
    var art: String
    var songs: [Song]
    var shelves: [(String, [MusicCard])]
}

/// the address of a TubeHaus server and, when it has accounts, a user name and password or a code to allow on a phone
@MainActor
struct ConnectServer: View {
    @State private var address = ""
    @State private var user = ""
    @State private var pass = ""
    @State private var busy = false
    @State private var problem: String?
    @State private var attempt: Task<Void, Never>?
    /// signing in with a code: the page to open, and the code it shows too
    @State private var page: String?
    @State private var code = ""
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        Group {
            if let page { allow(page) } else { form }
        }
        .padding(80)
        // Cancel or Menu ends the attempt too, rather than leaving it to finish (and sign in) after the sheet is gone
        .onDisappear { attempt?.cancel() }
    }

    private func start(_ run: @escaping @MainActor () async -> String?) {
        busy = true; problem = nil
        attempt = Task {
            let r = await run()
            guard !Task.isCancelled else { return }
            busy = false; page = nil
            if let r { problem = r } else { dismiss() }
        }
    }

    private func allow(_ page: String) -> some View {
        HStack(spacing: 80) {
            VStack(alignment: .leading, spacing: 32) {
                Text("Sign in with a code").font(Fonts.titleLarge)
                Text("Scan this with your phone, or open the address on any device where you can sign in to your server. Check that it shows the same code, then press Allow.")
                    .font(Fonts.bodySmall).foregroundStyle(Theme.sub).frame(maxWidth: 800, alignment: .leading)
                Text(String(page.split(separator: "?").first ?? "")).font(Fonts.bodyLarge).foregroundStyle(Theme.teal)
                Text(code).font(.system(size: 72, weight: .bold, design: .monospaced))
                HStack(spacing: 24) {
                    ProgressView()
                    Text("Waiting for you to allow it…").font(Fonts.bodySmall).foregroundStyle(Theme.sub)
                }
                TextButton("Cancel") {
                    attempt?.cancel()
                    busy = false; self.page = nil
                }
            }
            if let qr = qrCode(page) {
                Image(uiImage: qr).interpolation(.none).resizable().scaledToFit()
                    .padding(30).background(.white, in: RoundedRectangle(cornerRadius: 24))
                    .frame(width: 480, height: 480)
            }
        }
    }

    private var form: some View {
        VStack(alignment: .leading, spacing: 32) {
            Text("Connect to a TubeHaus server").font(Fonts.titleLarge)
            Text("Your library is shared with the server and your other devices, videos play through it, and the Music tab opens.")
                .font(Fonts.bodySmall).foregroundStyle(Theme.sub).frame(maxWidth: 1100, alignment: .leading)
            TextField("Address (tube.example.com)", text: $address).fieldText(first: true).font(Fonts.bodyLarge).frame(width: 900)
                .textContentType(.URL).autocorrectionDisabled().textInputAutocapitalization(.never)
            TextField("User name (if it has accounts)", text: $user).fieldText().font(Fonts.bodyLarge).frame(width: 900)
                .autocorrectionDisabled().textInputAutocapitalization(.never)
            SecureField("Password", text: $pass).fieldText().font(Fonts.bodyLarge).frame(width: 900)
            if let p = problem { Text(Server.say(p)).font(Fonts.bodySmall).foregroundStyle(Theme.error) }
            HStack(spacing: 24) {
                FilledButton(busy ? "Connecting…" : "Connect", enabled: !busy && !address.isEmpty) {
                    start { await Server.shared.connect(address, user: user, pass: pass) }
                }
                TextButton("Sign in with a code") {
                    guard !busy, !address.isEmpty else { return }
                    start { await Server.shared.signIn(address) { page = $0; code = $1 } }
                }
                TextButton("Cancel") { dismiss() }
            }
            Text("With a code there is nothing more to type here: you allow this Apple TV on your phone. It also works with single sign-on.")
                .font(Fonts.bodySmall).foregroundStyle(Theme.sub).frame(maxWidth: 1100, alignment: .leading)
        }
    }
}

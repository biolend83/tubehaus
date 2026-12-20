import Foundation
import Observation

// Home's recommendations, the same way as the Android app (common/.../rec/Recommend.kt), all on
// this TV: it learns from what you watch, how much of it, and what you like or hide, and keeps a
// score per channel and per keyword (a video's tags and #hashtags). Home is built from candidate
// pools (videos related to what you watched, new uploads from your subscriptions, searches for
// the words you like, the topics you picked) ranked by those scores, with every fifth slot kept
// for something new so the feed doesn't collapse into one topic.

/// what was learned
struct Taste: Codable {
    static let cap = 10.0
    /// a live stream has no length: half an hour of it watched counts as a whole video
    static let liveScale = 1800.0
    private static let decay = 0.98      // per day: old tastes fade

    var ch: [String: Double] = [:]
    var kw: [String: Double] = [:]
    /// what YouTube suggested next to the videos watched lately (newest last)
    var related: [Related] = []
    var hiddenVideos: [String] = []
    var pickedTopics = false
    var decayed: Double = 0

    struct Related: Codable {
        var id: String
        var videos: [Video]
    }

    private static let stop: Set<String> = ["shorts", "short", "youtubeshorts", "viral", "fyp", "trending", "video", "youtube", "new", "official"]

    /// words that describe a video: its tags and the #hashtags in its title
    static func tokens(_ title: String, _ keywords: [String] = []) -> [String] {
        let tags = title.split(separator: " ").filter { $0.hasPrefix("#") && $0.count > 2 }.map { String($0.dropFirst()) }
        var seen = Set<String>()
        return (keywords.prefix(15) + tags).map { $0.trimmingCharacters(in: .whitespaces).lowercased() }
            .map { $0.hasPrefix("#") ? String($0.dropFirst()) : $0 }
            .filter { (2...40).contains($0.count) && !stop.contains($0) && seen.insert($0).inserted }
            .prefix(20).map { $0 }
    }

    /// how much one viewing says you liked it: skipped < 0 < watched < finished < liked
    static func engagement(_ watched: Double, _ length: Double, liked: Bool) -> Double {
        let ratio = max(0, watched) / max(1, length)
        var e: Double
        switch ratio {
        case _ where watched < 2 || ratio < 0.15: e = -0.8
        case ..<0.5: e = 0.2
        case ..<0.85: e = 0.6
        default: e = 1.0
        }
        if liked { e += 2 }
        return e
    }

    private mutating func fade() {
        let now = Date().timeIntervalSince1970
        if decayed == 0 { decayed = now; return }
        let days = (now - decayed) / 86400
        guard days >= 0.25 else { return }
        let f = pow(Self.decay, days)
        ch = ch.mapValues { $0 * f }.filter { abs($0.value) >= 0.05 }
        kw = kw.mapValues { $0 * f }.filter { abs($0.value) >= 0.05 }
        decayed = now
    }

    mutating func learn(_ v: Video, keywords: [String], watched: Double, length: Double, liked: Bool) {
        fade()
        let e = Self.engagement(watched, length, liked: liked)
        if v.channelId.hasPrefix("UC") { ch[v.channelId] = min(Self.cap, max(-Self.cap, (ch[v.channelId] ?? 0) + e)) }
        for k in Self.tokens(v.title, keywords) { kw[k] = min(Self.cap, max(-Self.cap, (kw[k] ?? 0) + e * 0.5)) }
        if ch.count > 400 { ch = Dictionary(uniqueKeysWithValues: ch.sorted { abs($0.value) > abs($1.value) }.prefix(400).map { ($0.key, $0.value) }) }
        if kw.count > 600 { kw = Dictionary(uniqueKeysWithValues: kw.sorted { abs($0.value) > abs($1.value) }.prefix(600).map { ($0.key, $0.value) }) }
    }

    mutating func remember(_ id: String, _ videos: [Video]) {
        related.removeAll { $0.id == id }
        related.append(Related(id: id, videos: Array(videos.filter { !$0.short && !$0.live }.prefix(20))))
        if related.count > 40 { related.removeFirst(related.count - 40) }
    }
}

/// New uploads of every subscription, from their RSS feeds; kept for a quarter of an hour. What is live now goes on
/// top, from the channels' Live tabs (as the Android app does, #237).
@MainActor
@Observable
final class SubFeed {
    static let shared = SubFeed()
    private static let liveAskMax = 20
    private static let livePerChannel = 3

    private(set) var videos: [Video] = []
    private(set) var loading = false
    private var cache: [String: (at: Date, videos: [Video])] = [:]
    /// counts person switches: a load started before the last one is for someone else
    @ObservationIgnored private var run = 0

    /// someone else uses the TV now: the last person's feed is gone at once, and a load still on its way for
    /// them ends without showing it (each channel's own uploads and what is live on it stay, they're the same for
    /// anyone)
    func reset() {
        run += 1
        videos = []
        uploads = []
        loading = false
        liveLoading = false
    }

    /// the uploads as last read, newest first, without what is live
    private var uploads: [Video] = []

    /// a channel's Live tab when it was last read: whether it streamed lately, what is live (`seen`: when each
    /// stream was first seen live, epoch seconds)
    private struct LiveNow {
        var at: Date
        var recent: Bool
        var live: [Video]
        var seen: [String: Int]
    }
    private var live: [String: LiveNow] = [:]
    /// when each channel's Live tab was last asked for and answered (or failed): the order the due ones get their turn
    private var liveTried: [String: Date] = [:]
    /// asking what is live (after the uploads)
    private(set) var liveLoading = false

    /// what is live now on top, then the newest uploads, newest first (Shorts left out when they're hidden). The
    /// uploads show as soon as they're read; `live` then asks what is live and shows it on top. Home leaves it out.
    func load(force: Bool = false, live withLive: Bool = true) async {
        let mine = run
        if !loading { await loadUploads(force: force) }
        if withLive, run == mine { await loadLive() }
    }

    private func loadUploads(force: Bool) async {
        let mine = run
        loading = true
        defer { if run == mine { loading = false } }
        let subs = Library.shared.subscriptions.map(\.id)
        let now = Date()
        let todo = subs.filter { force || cache[$0].map { now.timeIntervalSince($0.at) > 900 } ?? true }
        // six channels at a time; one that fails keeps what it had
        await withTaskGroup(of: (String, [Video]?).self) { g in
            var it = todo.makeIterator()
            for _ in 0..<6 { if let c = it.next() { g.addTask { (c, try? await YT.feed(c)) } } }
            for await (c, vs) in g {
                if let vs { cache[c] = (Date(), vs) }
                guard run == mine else { g.cancelAll(); return }
                if let c = it.next() { g.addTask { (c, try? await YT.feed(c)) } }
            }
        }
        guard run == mine else { return }
        let keep = Set(subs)
        cache = cache.filter { keep.contains($0.key) }
        uploads = cache.values.flatMap { $0.videos }
            .filter { !($0.short && Settings.hideShorts) }
            .sorted { $0.publishedAt > $1.publishedAt }
        // cards still without a length ask again: a video newer than its channel's last answer can have one now
        if !todo.isEmpty { Lengths.shared.feedRead() }
        publish()
    }

    /// the feed as shown: what is live (of the channels still subscribed) on top of the uploads
    private func publish() {
        let subs = Library.shared.subscriptions.map(\.id)
        let keep = Set(subs)
        live = live.filter { keep.contains($0.key) }
        liveTried = liveTried.filter { keep.contains($0.key) }
        videos = withLive(uploads, subs)
    }

    // RSS lists a channel's 15 newest uploads, so a stream that began hours or days ago (a 24/7 radio, a news
    // channel's live desk) isn't in it, and one that is shows as a plain upload. The channel's Live tab says what is
    // live right now: read on each load for channels that streamed lately, once a day for the others, at most
    // liveAskMax a load, the ones whose last read was longest ago first. A TubeHaus server reads them already: its
    // feed says.

    private func loadLive() async {
        guard !liveLoading else { return }
        let mine = run
        liveLoading = true
        defer { if run == mine { liveLoading = false } }
        let fromServer = Server.shared.connected ? (try? await Server.shared.liveNow()) ?? nil : nil
        // someone else uses the TV now: their own load asks, from their server or their channels
        guard run == mine else { return }
        if let streams = fromServer {
            serverLive(streams)
        } else {
            guard !Task.isCancelled else { return }
            await lives(Library.shared.subscriptions.map(\.id), run: mine)
            guard run == mine else { return }
        }
        publish()
    }

    /// what the server's feed has live, instead of the channels' Live tabs (it reads them, and knows since when)
    private func serverLive(_ streams: [Video]) {
        let now = Date()
        var next: [String: LiveNow] = [:]
        for v in streams where !v.channelId.isEmpty {
            var s = next[v.channelId] ?? LiveNow(at: now, recent: true, live: [], seen: [:])
            if s.seen[v.id] != nil { continue }
            s.seen[v.id] = v.publishedAt
            if s.live.count < Self.livePerChannel { s.live.append(v) }
            next[v.channelId] = s
        }
        // the others have no state: read at once should the server go
        live = next
    }

    private func liveDue(_ c: String, _ now: Date) -> Bool {
        guard let s = live[c] else { return true }
        return now.timeIntervalSince(s.at) > (s.recent || !s.live.isEmpty ? 840 : 86400)
    }

    private func lives(_ subs: [String], run mine: Int) async {
        let now = Date()
        let due = subs.filter { liveDue($0, now) }
            .sorted { (liveTried[$0] ?? .distantPast) < (liveTried[$1] ?? .distantPast) }
            .prefix(Self.liveAskMax)
        // two at a time (few connections to YouTube at once); one that fails keeps what it had. A read cut short
        // (the page left) doesn't count as tried, nor do the ones not started.
        await withTaskGroup(of: (String, ChannelPage?, Bool).self) { g in
            func ask(_ c: String) {
                g.addTask {
                    do { return (c, try await YT.channel(c, tab: YT.liveTab), false) } catch {
                        return (c, nil, error is CancellationError || Task.isCancelled)
                    }
                }
            }
            var it = due.makeIterator()
            for _ in 0..<2 { if let c = it.next() { ask(c) } }
            for await (c, page, cut) in g {
                if !cut { liveTried[c] = Date() }
                if let page { readLive(c, page) }
                // someone else uses the TV now: the rest are the last person's channels
                guard run == mine else { g.cancelAll(); return }
                if !Task.isCancelled, let c = it.next() { ask(c) }
            }
        }
    }

    private func readLive(_ c: String, _ page: ChannelPage) {
        let t = Int(Date().timeIntervalSince1970)
        // only its own: should YouTube answer with another tab (a channel without a Live one), its shelves can hold
        // other channels' videos
        let vs = page.videos.items.compactMap(\.video).filter { $0.channelId.isEmpty || $0.channelId == c }
        let old = live[c]?.seen ?? [:]
        let on = vs.filter(\.live).sorted { $0.views > $1.views }
        // a stream already seen live keeps the time it was first seen, so the order doesn't shuffle each load
        var seen: [String: Int] = [:]
        for v in on { seen[v.id] = old[v.id] ?? t }
        let recent = !on.isEmpty || vs.contains { (Self.age($0.publishedText) ?? .max) < 30 * 86400 }
        let shown = on.prefix(Self.livePerChannel).map { v -> Video in
            var v = v
            v.channelId = c
            if v.author.isEmpty { v.author = page.name }
            v.publishedAt = seen[v.id] ?? t
            v.live = true
            return v
        }
        live[c] = LiveNow(at: Date(), recent: recent, live: shown, seen: seen)
    }

    /// the feed with what is live now on top, the channel whose stream went live last first; an upload the feed
    /// already lists is moved up instead of shown twice, or marked live where it is;
    /// past 30 minutes without a read (they fail, or YouTube walls them), a channel's streams aren't taken as live
    private func withLive(_ items: [Video], _ subs: [String]) -> [Video] {
        let now = Date()
        let states = subs.compactMap { live[$0] }.filter { now.timeIntervalSince($0.at) < 1800 }
        var ids = Set<String>()
        let top = states.filter { !$0.live.isEmpty }
            .sorted { ($0.seen.values.max() ?? 0) > ($1.seen.values.max() ?? 0) }
            .flatMap(\.live)
            .filter { ids.insert($0.id).inserted }
        let on = Set(states.flatMap { $0.seen.keys })
        return top + items.filter { !ids.contains($0.id) }.map { v in
            var v = v
            if on.contains(v.id) { v.live = true }
            return v
        }
    }

    private static let agoText = #/(?i)(\d+)\s*(second|sec|minute|min|hour|hr|day|week|wk|month|mo|year|yr|초|분|시간|일|주|개월|달|년)/#

    /// how long ago "3 days ago" / "3일 전" was, in seconds; nil when it can't be read rather than a wrong age: in
    /// languages other than English and Korean (whose short spellings would misread others), and for a premiere's
    /// date and time
    private static func age(_ text: String) -> Int? {
        let hl = Settings.hl
        guard hl == "en" || hl == "ko", text.firstMatch(of: #/\d[:h]\d\d/#) == nil,
              let m = text.firstMatch(of: agoText), let n = Int(m.1) else { return nil }
        switch m.2.lowercased() {
        case "second", "sec", "초": return n
        case "minute", "min", "분": return n * 60
        case "hour", "hr", "시간": return n * 3600
        case "day", "일": return n * 86400
        case "week", "wk", "주": return n * 7 * 86400
        case "month", "mo", "개월", "달": return n * 30 * 86400
        default: return n * 365 * 86400
        }
    }
}

@MainActor
final class Recommender {
    static let shared = Recommender()

    static let topics = [
        "Music", "Gaming", "News", "Science", "Technology", "Cooking", "Travel", "Sports", "Comedy",
        "Movies", "Podcasts", "Documentaries", "Fitness", "Art", "Nature", "Cars", "Anime", "Education", "DIY", "Finance",
    ]

    private struct Cand {
        var v: Video
        var src: String
        var tag: String?
    }

    private var pools: [String: (at: Date, items: [Cand])] = [:]

    func clearCache() { pools = [:] }

    private func pool(_ key: String, ttl: TimeInterval = 3600, _ fetch: @escaping () async throws -> [Cand]) async -> [Cand] {
        if let p = pools[key], Date().timeIntervalSince(p.at) < ttl { return p.items }
        let items = (try? await fetch()) ?? pools[key]?.items ?? []
        pools[key] = (Date(), items)
        return items
    }

    private func search(_ q: String, _ src: String) async throws -> [Cand] {
        try await YT.search(q, videosOnly: true).items.compactMap(\.video)
            .filter { !$0.short && !($0.lengthSec > 0 && $0.lengthSec <= 60) }
            .map { Cand(v: $0, src: src, tag: q) }
    }

    /// up to `n` videos for Home, leaving out `skip` (what's already shown)
    func home(_ n: Int = 40, skip: Set<String> = []) async -> [Video] {
        let lib = Library.shared
        let t = lib.taste
        var cands: [Cand] = []
        // videos related to what you watched lately
        for r in t.related { cands += r.videos.map { Cand(v: $0, src: "rel") } }
        // subscriptions: the last two weeks
        if !lib.subscriptions.isEmpty {
            if SubFeed.shared.videos.isEmpty { await SubFeed.shared.load(live: false) }
            let since = Int(Date().timeIntervalSince1970) - 14 * 86400
            // uploads only: what is live is on top of Subscriptions
            cands += SubFeed.shared.videos.filter { !$0.short && !$0.live && $0.publishedAt > since }
                .map { Cand(v: $0, src: "sub") }
        }
        // the words you like, and channels you like but aren't subscribed to
        let likedKw = t.kw.filter { $0.value > 0.5 }.sorted { $0.value > $1.value }.prefix(5).map { $0.key }
        let likedCh = t.ch.filter { $0.value > 1.5 && !lib.isSubscribed($0.key) }.sorted { $0.value > $1.value }.prefix(4).map { $0.key }
        var seeds = likedKw
        if cands.count < 30 {
            for topic in Self.topics.shuffled() where seeds.count < 4 && !seeds.contains(topic.lowercased()) { seeds.append(topic) }
        }
        await withTaskGroup(of: [Cand].self) { g in
            for k in seeds {
                let src = likedKw.contains(k) ? "kw" : "pop"
                g.addTask { await self.pool("kw:\(k)") { try await self.search(k, src) } }
            }
            for c in likedCh {
                g.addTask { await self.pool("ch:\(c)") { try await YT.feed(c).filter { !$0.short }.map { Cand(v: $0, src: "chan") } } }
            }
            for await list in g { cands += list }
        }
        return rank(cands, n, skip: skip, t)
    }

    nonisolated static func isShort(_ v: Video) -> Bool { v.short || (1...180).contains(v.lengthSec) }

    /// Discover: six topics you don't usually watch, ranked as for someone new (your likes aren't used)
    func discover(_ n: Int = 40, skip: Set<String> = []) async -> [Video] {
        let liked = Set(Library.shared.taste.kw.filter { $0.value > 0.5 }.map(\.key))
        let topics = Self.topics.filter { !liked.contains($0.lowercased()) }.shuffled().prefix(6)
        var cands: [Cand] = []
        await withTaskGroup(of: [Cand].self) { g in
            for k in topics { g.addTask { await self.pool("kw:\(k)") { try await self.search(k, "pop") } } }
            for await list in g { cands += list }
        }
        return rank(cands, n, skip: skip, Taste())
    }

    /// Shorts for the Shorts tab: from your subscriptions, channels you like, words you like, and popular ones
    func shorts(skip: Set<String> = []) async -> [Video] {
        let lib = Library.shared
        let t = lib.taste
        var lists: [[Video]] = []
        if !lib.subscriptions.isEmpty {
            if SubFeed.shared.videos.isEmpty { await SubFeed.shared.load(live: false) }
            lists.append(SubFeed.shared.videos.filter(Recommender.isShort).shuffled())
        }
        let likedCh = t.ch.filter { $0.value > 0.5 && !lib.isSubscribed($0.key) }.sorted { $0.value > $1.value }.prefix(6).map { $0.key }
        let likedKw = t.kw.filter { $0.value > 0.5 }.sorted { $0.value > $1.value }.prefix(4).map { $0.key }
        await withTaskGroup(of: [Video].self) { g in
            for c in likedCh {
                g.addTask { await self.pool("shorts-ch:\(c)", ttl: 1800) { try await YT.feed(c).map { Cand(v: $0, src: "chan") } }.map(\.v).filter(Recommender.isShort) }
            }
            for k in likedKw {
                g.addTask {
                    await self.pool("shorts-kw:\(k)", ttl: 1800) {
                        try await YT.search("\(k) #shorts", filter: .short).items.compactMap(\.video).map { Cand(v: $0, src: "kw") }
                    }.map(\.v).filter(Recommender.isShort)
                }
            }
            g.addTask {
                await self.pool("shorts-pop", ttl: 1800) {
                    try await YT.search("#shorts", filter: .short).items.compactMap(\.video).map { Cand(v: $0, src: "pop") }
                }.map(\.v).filter(Recommender.isShort)
            }
            for await list in g { lists.append(list.shuffled()) }
        }
        // one from each list in turn, so no single source fills the screen
        let hidden = Set(t.hiddenVideos).union(skip)
        var out: [Video] = []
        var seen = Set<String>()
        var i = 0
        while lists.contains(where: { i < $0.count }) {
            for l in lists where i < l.count {
                let v = l[i]
                if hidden.contains(v.id) || (t.ch[v.channelId] ?? 0) <= -3 || !seen.insert(v.id).inserted { continue }
                out.append(v)
            }
            i += 1
        }
        return out
    }

    private func rank(_ items: [Cand], _ n: Int, skip: Set<String>, _ t: Taste) -> [Video] {
        let lib = Library.shared
        let hidden = Set(t.hiddenVideos).union(skip)
        let bonus = ["sub": 0.6, "rel": 0.5, "chan": 0.4, "kw": 0.25, "pop": 0.0]
        let now = Int(Date().timeIntervalSince1970)
        var best: [String: (score: Double, c: Cand)] = [:]
        for c in items {
            let v = c.v
            if hidden.contains(v.id) || lib.finished(v.id) || (Settings.hideShorts && v.short) { continue }
            let toks = Taste.tokens(v.title, c.tag.map { [$0] } ?? [])
            let kw = toks.isEmpty ? 0 : toks.reduce(0) { $0 + (t.kw[$1] ?? 0) } / Double(toks.count).squareRoot()
            let fresh = v.publishedAt > 0 && now - v.publishedAt < 3 * 86400
            let s = (t.ch[v.channelId] ?? 0) * 0.5 + 0.6 * kw + (bonus[c.src] ?? 0)
                + 0.1 * log10(1 + Double(v.views)) / 7 + (fresh ? 0.25 : 0) + gauss() * 0.2
            if let old = best[v.id] {
                // the same video from several pools: the best score plus a little for each extra pool
                best[v.id] = (max(old.score, s) + 0.15, s > old.score ? c : old.c)
            } else {
                best[v.id] = (s, c)
            }
        }
        let ranked = best.values.sorted { $0.score > $1.score }.map { $0.c }
        var explore = ranked.filter { $0.src == "pop" || $0.src == "kw" }.shuffled()
        var out: [Video] = []
        var ids = Set<String>()
        var perCh: [String: Int] = [:]
        func take(_ c: Cand) -> Bool {
            let v = c.v
            if ids.contains(v.id) || (!v.channelId.isEmpty && (perCh[v.channelId] ?? 0) >= 3) { return false }
            if (t.ch[v.channelId] ?? 0) <= -3 { return false }      // channels you keep skipping
            out.append(v); ids.insert(v.id)
            perCh[v.channelId, default: 0] += 1
            return true
        }
        for c in ranked {
            if out.count >= n { break }
            if out.count % 5 == 4 {       // every 5th slot: something new
                while let e = explore.popLast() { if take(e) { break } }
                if out.count >= n { break }
            }
            _ = take(c)
        }
        return out
    }

    private func gauss() -> Double {
        let u = max(Double.random(in: 0..<1), 1e-9), v = Double.random(in: 0..<1)
        return (-2 * log(u)).squareRoot() * cos(2 * .pi * v)
    }
}

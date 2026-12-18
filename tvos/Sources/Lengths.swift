import Foundation
import Observation
import SwiftUI

/// The lengths the subscription feed lacks (#131): it comes from each channel's RSS, which has none. A channel's
/// Videos tab lists its recent videos with their lengths, and its Live tab the streams that ended, so they are asked
/// for the videos without a length on screen; a card that leaves the screen before its turn asks nothing (as the other
/// apps' Lengths.kt, #521).
@MainActor
@Observable
final class Lengths {
    static let shared = Lengths()

    /// goes up with each read of the subscription feed: cards still without a length want it again
    private(set) var round = 0

    private final class Asked {
        var answers = LengthAnswers()
        /// the videos on screen waiting for this channel's answers, one channel request at a time
        var queue: [Video] = []
        var busy = false

        func waits(_ id: String) -> Bool { queue.contains { $0.id == id } }
    }

    /// video id → its length once known (0 until then)
    @ObservationIgnored private var known: [String: KnownLength] = [:]
    @ObservationIgnored private var channels: [String: Asked] = [:]
    /// requests under way: at most two at once, fewer connections to YouTube than the other apps' three
    @ObservationIgnored private var running = 0
    @ObservationIgnored private var waiting: [CheckedContinuation<Void, Never>] = []

    func of(_ v: Video) -> Int { v.lengthSec > 0 ? v.lengthSec : entry(v.id).sec }

    /// LIVE, SHORTS or the length, on the picture
    func badge(_ v: Video) -> String { v.live ? "LIVE" : v.short ? "SHORTS" : duration(of(v)) }

    func feedRead() { round += 1 }

    /// the lengths in a list that was read anyway
    func learn(_ videos: [Video]) {
        for v in videos where v.lengthSec > 0 && entry(v.id).sec != v.lengthSec { entry(v.id).sec = v.lengthSec }
    }

    /// looks up `v`'s channel when the video has no length yet and asking can bring one (`LengthAnswers`)
    func want(_ v: Video) {
        guard v.lengthSec <= 0, !v.live, !v.short, !v.channelId.isEmpty, entry(v.id).sec == 0 else { return }
        let c = channels[v.channelId] ?? Asked()
        channels[v.channelId] = c
        if !c.waits(v.id) { c.queue.append(v) }
        guard !c.busy else { return }
        c.busy = true
        Task {
            // one at a time for a channel: its other videos on screen mostly find their length in the same answer
            while let v = c.queue.first {
                while entry(v.id).sec == 0,
                      let tab = c.answers.next(v.id, publishedAt: v.publishedAt * 1000, now: Self.nowMs) {
                    await acquire()
                    // its card may have left the screen while it waited for its turn
                    guard c.waits(v.id) else { release(); break }
                    let page = try? await YT.channel(v.channelId, tab: tab.params)
                    release()
                    c.answers.got(tab, page, now: Self.nowMs)
                    if let page { learn(page.videos.items.compactMap(\.video)) }
                }
                c.queue.removeAll { $0.id == v.id }
            }
            c.busy = false
        }
    }

    /// `v`'s card left the screen: its turn, if it hasn't come yet, is dropped
    func unwant(_ v: Video) {
        channels[v.channelId]?.queue.removeAll { $0.id == v.id }
    }

    private func entry(_ id: String) -> KnownLength {
        if let k = known[id] { return k }
        let k = KnownLength()
        known[id] = k
        return k
    }

    private func acquire() async {
        while running >= 2 { await withCheckedContinuation { waiting.append($0) } }
        running += 1
    }

    private func release() {
        running -= 1
        if !waiting.isEmpty { waiting.removeFirst().resume() }
    }

    private static var nowMs: Int { Int(Date().timeIntervalSince1970 * 1000) }
}

/// one video's length for `Lengths`, observed on its own: a length that arrives redraws only that video's cards
@MainActor
@Observable
final class KnownLength {
    var sec = 0
}

/// What one channel's tabs answered, and so which of them to ask for a video still without a length (times in ms).
/// A tab is asked again only when that can help: after a failure, for a video newer than its answer, and, less often,
/// for one it listed without a length (a stream that was on or still to come).
struct LengthAnswers {
    enum Tab {
        case videos, live

        var params: String { self == .videos ? YT.videosTab : "EgdzdHJlYW1z8gYECgJ6AA%3D%3D" }
    }

    /// `without`: the videos listed without a length; nil when the tab couldn't be read
    private struct Answer {
        let at: Int
        let without: Set<String>?
    }

    private var answers: [Tab: Answer] = [:]
    private var streams = false

    private static let soon = 2 * 60_000
    private static let later = 30 * 60_000
    /// a new video can be in the RSS feed some minutes before it is in its channel's tab
    private static let lag = 5 * 60_000

    func next(_ id: String, publishedAt: Int, now: Int) -> Tab? {
        if due(.videos, id, publishedAt, now) { return .videos }
        // streams are only in the Live tab, and not every channel has one: asked once the Videos tab answered without
        // the video. A video without a date isn't from the feed but from the history, and mostly too old for either tab
        let elsewhere = answers[.videos]?.without?.contains(id) == false
        if streams && publishedAt > 0 && elsewhere && due(.live, id, publishedAt, now) { return .live }
        return nil
    }

    mutating func got(_ tab: Tab, _ page: ChannelPage?, now: Int) {
        let without = page.map { p in Set(p.videos.items.compactMap(\.video).filter { $0.lengthSec <= 0 }.map(\.id)) }
        answers[tab] = Answer(at: now, without: without)
        if let page { streams = page.tabs.contains("streams") }
    }

    private func due(_ tab: Tab, _ id: String, _ publishedAt: Int, _ now: Int) -> Bool {
        guard let a = answers[tab] else { return true }
        let age = now - a.at
        guard let without = a.without, publishedAt <= a.at - Self.lag else { return age >= Self.soon }
        return without.contains(id) && age >= Self.later
    }
}

extension View {
    /// a video without its length (the subscription feed's): its channel is asked for it while the card is on screen,
    /// again after each read of the feed while it still has none
    func wantsLength(_ v: Video) -> some View {
        // only a card still without its length follows the feed's reads (and redraws with them)
        let lengths = Lengths.shared
        let has = v.lengthSec > 0 || v.live || v.short || lengths.of(v) > 0
        return task(id: has ? v.id : "\(v.id) \(lengths.round)") { lengths.want(v) }
            .onDisappear { Lengths.shared.unwant(v) }
    }
}

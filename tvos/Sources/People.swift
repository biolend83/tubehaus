import CryptoKit
import SwiftUI

/// The people who use this Apple TV, each with their own library, recommendations and TubeHaus
/// server login (Library.swift, Server.swift keep them in that person's UserDefaults). The app asks
/// "Who's watching?" each time it opens; someone can protect theirs with a PIN. As the Android TV app.
enum People {
    struct List: Codable {
        /// who is using it now; "" is the first person, whose things were always in the TV's own UserDefaults
        var current = ""
        /// everyone as "id:name" ("" for the first person)
        var names: [String] = []
        var firstName = ""
        /// person id → their PIN, hashed
        var pins: [String: String] = [:]
    }

    /// kept in UserDefaults, and here so SwiftUI sees it change: what shows a name or a PIN (Settings,
    /// "Who's watching?") is drawn again as soon as someone is added, renamed, removed or switched to
    @Observable
    fileprivate final class Store {
        var list = UserDefaults.standard.data(forKey: "people").flatMap { try? JSONDecoder().decode(List.self, from: $0) } ?? List()
    }
    private static let store = Store()

    static var list: List {
        get { store.list }
        set {
            if let d = try? JSONEncoder().encode(newValue) { UserDefaults.standard.set(d, forKey: "people") }
            store.list = newValue
        }
    }

    static var current: String { list.current }

    static func defaults(for id: String) -> UserDefaults {
        id.isEmpty ? .standard : (UserDefaults(suiteName: "tubehaus.person." + id) ?? .standard)
    }

    static func id(_ entry: String) -> String { entry.isEmpty ? "" : String(entry.prefix { $0 != ":" }) }

    static func name(_ entry: String) -> String {
        if entry.isEmpty {
            // the first person's name is set in Settings → Your name; until then their TubeHaus server login
            // (before any "@") says who they are better than "First person"
            if !list.firstName.isEmpty { return list.firstName }
            return firstLogin.isEmpty ? "First person" : firstLogin
        }
        guard let i = entry.firstIndex(of: ":") else { return entry }
        return String(entry[entry.index(after: i)...])
    }

    /// the first person's TubeHaus server login before any "@"; "" when they have none
    static var firstLogin: String {
        String((UserDefaults.standard.string(forKey: "serverUser") ?? "").prefix { $0 != "@" })
    }

    /// everyone, the first person included even before anyone was added
    static var everyone: [String] { list.names.isEmpty ? [""] : list.names }

    /// someone new, with an empty library; the person using the TV keeps their name
    static func add(_ name: String) -> String {
        var l = list
        let id = "p" + String(Int(Date().timeIntervalSince1970 * 1000), radix: 36)
        if l.names.isEmpty { l.names = [""] }
        l.names.append("\(id):\(name.replacingOccurrences(of: ":", with: ""))")
        list = l
        return id
    }

    /// a name as it's kept: no ":" (it separates the id in `names`), no spaces around it, at most 30 characters
    static func cleanName(_ name: String) -> String {
        String(name.replacingOccurrences(of: ":", with: "").trimmingCharacters(in: .whitespaces).prefix(30))
    }

    /// someone's name on this TV changes (their library and server login stay as they are)
    static func rename(_ id: String, _ name: String) {
        let n = cleanName(name)
        guard !n.isEmpty else { return }
        var l = list
        if id.isEmpty {
            l.firstName = n
        } else if let i = l.names.firstIndex(where: { Self.id($0) == id }) {
            l.names[i] = "\(id):\(n)"
        }
        list = l
    }

    /// someone else leaves: their things on this TV are deleted (never the one using it now)
    static func remove(_ id: String) {
        guard id != current else { return }
        if !id.isEmpty { UserDefaults.standard.removePersistentDomain(forName: "tubehaus.person." + id) }
        var l = list
        l.names.removeAll { Self.id($0) == id }
        l.pins[id] = nil
        list = l
    }

    static func hasPin(_ id: String) -> Bool { list.pins[id] != nil }
    static func pinOK(_ id: String, _ pin: String) -> Bool { list.pins[id].map { $0 == hash(id, pin) } ?? true }
    static func setPin(_ id: String, _ pin: String?) {
        var l = list
        l.pins[id] = pin.map { hash(id, $0) }
        list = l
    }

    private static func hash(_ id: String, _ pin: String) -> String {
        SHA256.hash(data: Data("tubehaus-person:\(id):\(pin)".utf8)).map { String(format: "%02x", $0) }.joined()
    }

    /// someone else uses the TV now: their library, their server, Home again
    @MainActor
    static func switchTo(_ id: String) {
        guard id != current else { return }
        PlayerModel.shared.close()
        MusicPlayer.shared.stop()
        ShortsModel.shared.reset()
        var l = list
        l.current = id
        list = l
        Library.shared.switchTo(id)
        Server.shared.reload()
        Recommender.shared.clearCache()
        SubFeed.shared.reset()
        Nav.shared.go(.home)
        Task { await Server.shared.sync() }
    }
}

/// "Who's watching?": everyone as a big round letter and "Add a person"; OK picks (their PIN first, if they set one).
/// Asked when the app opens, and from Settings to switch to someone else.
struct WhoIsWatching: View {
    /// who picked (or was just added); the caller switches to them, once nothing is shown over this
    let done: (String) -> Void
    @State private var asking: String?
    @State private var adding = false
    /// picked in a sheet (their PIN given, or just added): told once the sheet has closed
    @State private var picked: String?

    var body: some View {
        VStack(spacing: 64) {
            Text("Who's watching?").font(.system(size: 64, weight: .semibold))
            HStack(spacing: 56) {
                ForEach(People.everyone, id: \.self) { e in
                    let id = People.id(e)
                    Tile(letter: String(People.name(e).prefix(1)).uppercased(), name: People.name(e), locked: People.hasPin(id)) {
                        if People.hasPin(id) && id != People.current { asking = id } else { done(id) }
                    }
                    .modifier(FocusIf(on: id == People.current))
                }
                Tile(letter: "+", name: "Add a person", locked: false) { adding = true }
            }
            .focusSection()
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(Theme.bg)
        .foregroundStyle(Theme.text)
        .sheet(item: Binding(get: { asking.map(Asked.init) }, set: { asking = $0?.id }), onDismiss: told) { a in
            PinEntry(title: "PIN for \(People.name(People.everyone.first { People.id($0) == a.id } ?? ""))") { pin in
                guard People.pinOK(a.id, pin) else { return false }
                picked = a.id
                asking = nil
                return true
            }
        }
        .sheet(isPresented: $adding, onDismiss: told) {
            AddPerson { picked = $0 }
        }
    }

    private func told() {
        if let id = picked { picked = nil; done(id) }
    }

    private struct Asked: Identifiable { let id: String }

    private struct FocusIf: ViewModifier {
        let on: Bool
        func body(content: Content) -> some View { if on { content.firstFocus() } else { content } }
    }

    struct Tile: View {
        let letter: String
        let name: String
        let locked: Bool
        let action: () -> Void

        var body: some View {
            Button(action: action) { EmptyView() }
                .buttonStyle(Look(letter: letter, name: name, locked: locked))
        }

        private struct Look: ButtonStyle {
            let letter: String, name: String, locked: Bool
            func makeBody(configuration: Configuration) -> some View { Face(letter: letter, name: name, locked: locked, pressed: configuration.isPressed) }
        }

        private struct Face: View {
            let letter: String, name: String, locked: Bool, pressed: Bool
            @Environment(\.isFocused) private var focused

            var body: some View {
                VStack(spacing: 24) {
                    Text(letter).font(.system(size: 88, weight: .bold))
                        .foregroundStyle(focused ? Color.black : Theme.teal)
                        .frame(width: 220, height: 220)
                        .background(Circle().fill(focused ? Color.white : Theme.chip))
                    Text(locked ? "\(name) 🔒" : name).font(.system(size: 32, weight: focused ? .semibold : .regular))
                        .lineLimit(1).frame(maxWidth: 280)
                }
                .scaleEffect(pressed ? 0.95 : focused ? 1.08 : 1)
                .animation(.easeOut(duration: 0.15), value: focused)
            }
        }
    }
}

/// four to eight digits; `check` says whether it was right (wrong: it empties and says so)
struct PinEntry: View {
    let title: String
    let check: (String) -> Bool
    @State private var pin = ""
    @State private var wrong = false
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(spacing: 40) {
            Text(title).font(Fonts.titleLarge)
            SecureField("PIN", text: $pin).fieldText(first: true)
                .keyboardType(.numberPad)
                .font(Fonts.bodyLarge).frame(width: 600)
                .onSubmit(submit)
            if wrong { Text("Wrong PIN").font(Fonts.bodyMedium).foregroundStyle(Theme.error) }
            HStack(spacing: 24) {
                FilledButton("OK", enabled: pin.count >= 4, action: submit)
                TextButton("Cancel") { dismiss() }
            }
        }
        .padding(80)
    }

    private func submit() {
        let p = pin.filter(\.isNumber)
        guard p.count >= 4 else { return }
        if !check(p) { wrong = true; pin = "" }
    }
}

/// a name for someone new. The person using the TV changes their own in Settings → Your name; only a first
/// person with no name at all (none set, no server login) is asked for theirs here, in a field of its own
struct AddPerson: View {
    /// the new person's id, before the sheet closes; the caller switches to them once it has
    let done: (String) -> Void
    @State private var name = ""
    @State private var first = ""
    private let asksFirst = People.list.names.isEmpty && People.list.firstName.isEmpty && People.firstLogin.isEmpty
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(alignment: .leading, spacing: 32) {
            Text("Add a person").font(Fonts.titleLarge)
            Text("They start with an empty library: their own subscriptions, history and recommendations, and their own TubeHaus server login.")
                .font(Fonts.bodySmall).foregroundStyle(Theme.sub).frame(maxWidth: 1100, alignment: .leading)
            Text("Their name").font(Fonts.bodySmall).foregroundStyle(Theme.sub)
            TextField("Name", text: $name).fieldText(first: true).font(Fonts.bodyLarge).frame(width: 800)
            if asksFirst {
                Text("Your name, for the library on this TV now (optional: “First person” until you set it)")
                    .font(Fonts.bodySmall).foregroundStyle(Theme.sub)
                TextField("Your name", text: $first).fieldText().font(Fonts.bodyLarge).frame(width: 800)
            }
            HStack(spacing: 24) {
                FilledButton("Add", enabled: !name.trimmingCharacters(in: .whitespaces).isEmpty) {
                    let n = String(name.trimmingCharacters(in: .whitespaces).prefix(30))
                    if asksFirst { People.rename("", first) }       // nothing when it's left empty
                    let id = People.add(n)
                    done(id)
                    dismiss()
                }
                TextButton("Cancel") { dismiss() }
            }
        }
        .padding(80)
    }
}

/// someone else leaves this TV: everyone but the person using it as in "Who's watching?", OK on one asks their
/// PIN if they set one, then "Remove <name>?". Back (upper left) or Menu goes back to Settings; so does removing
/// the last of them
struct RemovePerson: View {
    /// whose PIN is asked
    @State private var unlocking: String?
    /// their PIN was right: asked "Remove <name>?" once the PIN sheet has closed
    @State private var unlocked: String?
    /// whose "Remove <name>?" is shown
    @State private var confirming: String?
    @FocusState private var focused: String?
    @Environment(\.dismiss) private var dismiss

    /// everyone but the person using the TV
    private var others: [String] { People.everyone.map(People.id).filter { $0 != People.current } }

    var body: some View {
        VStack(spacing: 64) {
            Text("Remove someone").font(.system(size: 64, weight: .semibold))
            HStack(spacing: 56) {
                ForEach(others, id: \.self) { id in
                    let name = Self.name(id)
                    WhoIsWatching.Tile(letter: String(name.prefix(1)).uppercased(), name: name, locked: People.hasPin(id)) {
                        if People.hasPin(id) { unlocking = id } else { confirming = id }
                    }
                    .focused($focused, equals: id)
                }
            }
            .focusSection()
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .overlay(alignment: .top) {
            // Back in the upper left as well as Menu; the whole top row is its focus section, so Up from any tile
            // reaches it
            HStack {
                IconButton(icon: "chevron.left", size: 56) { dismiss() }
                    .accessibilityLabel("Back")
                Spacer()
            }
            .padding(.horizontal, 64).padding(.top, 48)
            .focusSection()
        }
        .background(Theme.bg)
        .foregroundStyle(Theme.text)
        .defaultFocus($focused, others.first)
        .sheet(item: Binding(get: { unlocking.map(Asked.init) }, set: { unlocking = $0?.id }), onDismiss: {
            if let id = unlocked { unlocked = nil; confirming = id }
        }) { a in
            PinEntry(title: "PIN for \(Self.name(a.id)), to remove them") { pin in
                guard People.pinOK(a.id, pin) else { return false }
                unlocked = a.id
                unlocking = nil
                return true
            }
        }
        .confirmationDialog(confirming.map { "Remove \(Self.name($0))?" } ?? "",
                            isPresented: Binding(get: { confirming != nil }, set: { if !$0 { confirming = nil } }),
                            titleVisibility: .visible, presenting: confirming) { id in
            Button("Remove \(Self.name(id))", role: .destructive) { remove(id) }
        } message: { id in
            // the first person's library is the TV's own, kept with its settings: it isn't deleted (People.remove)
            Text(id.isEmpty
                 ? "They're taken off “Who's watching?”. Their library stays on this TV: "
                   + "it's the one the TV had before anyone was added."
                 : "Their subscriptions, history, recommendations and TubeHaus server login on this TV are deleted. "
                   + "What's on a TubeHaus server stays there.")
        }
    }

    private static func name(_ id: String) -> String {
        People.name(People.everyone.first { People.id($0) == id } ?? "")
    }

    /// the remote goes to the tile that took their place (or the one before, when theirs was last), once the
    /// dialog has closed and given it back; with no one left to remove, back to Settings
    private func remove(_ id: String) {
        let was = others
        People.remove(id)
        let now = others
        let next = was.firstIndex(of: id).flatMap { $0 < now.count ? now[$0] : now.last } ?? now.first
        Task {
            try? await Task.sleep(nanoseconds: 150_000_000)
            if let next { focused = next } else { dismiss() }
        }
    }

    private struct Asked: Identifiable { let id: String }
}

/// a new name for the person using the TV
struct RenamePerson: View {
    /// the name they set; empty for a first person who hasn't, whose name now comes from their server login
    /// (shown as the hint), so saving it as it is doesn't fix that name in place
    @State private var name = People.current.isEmpty ? People.list.firstName : Self.shown
    private static var shown: String { People.name(People.everyone.first { People.id($0) == People.current } ?? "") }
    @Environment(\.dismiss) private var dismiss

    var body: some View {
        VStack(alignment: .leading, spacing: 32) {
            Text("Your name").font(Fonts.titleLarge)
            Text("As it's shown in “Who's watching?” on this TV.")
                .font(Fonts.bodySmall).foregroundStyle(Theme.sub).frame(maxWidth: 1100, alignment: .leading)
            TextField(Self.shown, text: $name).fieldText(first: true).font(Fonts.bodyLarge).frame(width: 800)
            HStack(spacing: 24) {
                FilledButton("Save", enabled: !People.cleanName(name).isEmpty) {
                    People.rename(People.current, name)
                    dismiss()
                }
                TextButton("Cancel") { dismiss() }
            }
        }
        .padding(80)
    }
}

/// a new PIN for the person using the TV, typed twice; or none
struct SetPin: View {
    @State private var pin = ""
    @State private var again = ""
    @Environment(\.dismiss) private var dismiss
    private let me = People.current

    var body: some View {
        VStack(alignment: .leading, spacing: 32) {
            Text("PIN for \(People.name(People.everyone.first { People.id($0) == me } ?? ""))").font(Fonts.titleLarge)
            Text("Asked before switching to you, so others can't open your library").font(Fonts.bodySmall).foregroundStyle(Theme.sub)
            SecureField("PIN (4 to 8 digits)", text: $pin).fieldText(first: true)
                .keyboardType(.numberPad).font(Fonts.bodyLarge).frame(width: 600)
            SecureField("PIN again", text: $again).fieldText().keyboardType(.numberPad).font(Fonts.bodyLarge).frame(width: 600)
            if again.count >= 4 && again != pin { Text("The two PINs are different").font(Fonts.bodySmall).foregroundStyle(Theme.error) }
            HStack(spacing: 24) {
                let ok = pin.filter(\.isNumber).count >= 4 && pin.count <= 8 && pin == again && pin.allSatisfy(\.isNumber)
                FilledButton("OK", enabled: ok) { People.setPin(me, pin); dismiss() }
                if People.hasPin(me) { TextButton("Remove PIN", color: Theme.error) { People.setPin(me, nil); dismiss() } }
                TextButton("Cancel") { dismiss() }
            }
        }
        .padding(80)
    }
}

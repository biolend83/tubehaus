// From tvos/: swiftc Sources/AudioStart.swift tests/AudioStartChecks.swift -o /tmp/tubehaus-audiostart-checks
// Then run /tmp/tubehaus-audiostart-checks. The cases are the Android app's OriginalFirstTest (#581).
import Foundation

@main
struct AudioStartChecks {
    /// a track in AAC (as big in every language) and in Opus, `mb` big; `kind`: YouTube's tag, nil for none
    static func track(_ id: String, _ mb: Double, _ kind: String?) -> [AudioStart.File] {
        [(140, false), (251, true)].map { itag, opus in
            let lang = id.split(separator: ".")[0]
            let tags = kind.map { "&xtags=acont%3D\($0)%3Alang%3D\(lang)" } ?? ""
            let url = "https://r1---sn-a.googlevideo.com/videoplayback?itag=\(itag)" + tags
            return AudioStart.File(track: id, url: url, opus: opus, itag: itag, size: Int((opus ? mb : 84.4) * 1e6))
        }
    }

    static func start(_ files: [AudioStart.File], _ lang: String = "en") -> String? {
        AudioStart.choice(files, lang: lang)?.dubs.first
    }

    static func main() {
        // 3cG5wEghxn4: 8 s of silence, 2 s of music, over and over, in its "original"; the sizes are YouTube's
        let hollow = track("de.3", 84.505, "dubbed") + track("en-GB.3", 84.505, "dubbed")
            + track("en-US.3", 84.505, "dubbed") + track("fr.3", 84.505, "dubbed") + track("vro.4", 21.079, "original")

        // a video starts in its original language: a made-up Korean one with an automatic dub, and a real one's
        // sizes, the smallest original of those measured (0.85)
        precondition(start(track("en-US.10", 13.5, "dubbed-auto") + track("ko.4", 18.0, "original")) == nil)
        precondition(start(track("de.3", 76.7, "dubbed") + track("en.4", 65.6, "original")
            + track("es.3", 77.2, "dubbed"), "de") == nil)

        // an original of mostly silence is left for the dub in the app's language
        precondition(start(hollow, "de") == "de")
        precondition(start(hollow, "en-US") == "en-US")
        precondition(start(hollow, "en") == "en-GB", "any English")
        precondition(start(hollow, "fr-CA") == "fr", "a regional one")
        precondition(start(hollow, "lt") == "en-GB", "not in Lithuanian: English")
        precondition(start(hollow.filter { !$0.lang.hasPrefix("en") }, "lt") == "de", "nor in English: the first")
        // then the others in their order, for a player list without the first
        let fr = AudioStart.Choice(original: "vro", dubs: ["fr", "en-GB", "de", "en-US"])
        precondition(AudioStart.choice(hollow, lang: "fr") == fr)

        // an automatic dub is never the way out: it's made from the original
        precondition(start(track("en-US.10", 40.0, "dubbed-auto") + track("ja.4", 10.0, "original")) == nil)
        precondition(start(track("en-US.10", 20.0, "dubbed-auto") + track("es.3", 84.5, "dubbed")
            + track("aa.4", 24.8, "original")) == "es")

        // without tags the track's id says it
        precondition(start(track("en.3", 17.0, nil) + track("ko.4", 18.0, nil)) == nil)
        precondition(start(track("en.3", 84.5, nil) + track("vro.4", 21.0, nil)) == "en")
        let one = track("en.4", 18.0, nil).map { var f = $0; f.track = ""; return f }
        precondition(AudioStart.choice(one, lang: "en") == nil, "one track: as it came")

        // with AAC alone there is nothing to go by
        precondition(start(hollow.filter { !$0.opus }) == nil)

        // base64 xtags (a SABR address's, as the TubeHaus server lists it): {acont: original, lang: vro}
        let sabr = "/companion/sabr?itag=251&xtags=ChEKBWFjb250EghvcmlnaW5hbAoLCgRsYW5nEgN2cm8"
        let b64 = AudioStart.File(track: "vro.4", url: sabr, opus: true, itag: 251, size: 21_079_000)
        precondition(b64.tag == "original")
        precondition(AudioStart.xtags("Cg8KBWFjb250EgZkdWJiZWQKCgoEbGFuZxICZGU") == ["acont": "dubbed", "lang": "de"])
        precondition(AudioStart.xtags("not base64!") == [:] && AudioStart.xtags("") == [:])
        precondition(AudioStart.xtags("CgUKA2FiYw") == ["abc": ""], "a key without a value")
        precondition(AudioStart.xtags("Cv8B") == [:], "a length past the end")

        // the player's list: which option to start in
        let vro = AudioStart.Choice(original: "vro", dubs: ["en-US"])
        // base64-only tags: the stream's default (the dub in the request's language, en-US) was taken for the
        // original's language, but the dub is still picked, and the unnamed original isn't
        precondition(AudioStart.option(["en-US", "vro"], original: nil, vro) == 0)
        precondition(AudioStart.option(["vro", "en-US"], original: nil, vro) == 1)
        precondition(AudioStart.option(["vro"], original: nil, vro) == nil, "no dub in the list: the original")
        precondition(AudioStart.option(["en", "vro"], original: 1, vro) == 0, "a regional one")
        precondition(AudioStart.option(["EN-us", nil], original: 1, vro) == 0)
        // named " - original": only that one is left out, whatever its language
        let same = AudioStart.Choice(original: "en-US", dubs: ["en-US"])
        precondition(AudioStart.option(["en-US", "en-US"], original: 0, same) == 1)
        precondition(AudioStart.option(["en-US"], original: nil, same) == nil, "unnamed: not in its language")
        // exact languages first: an en-US dub of another kind doesn't beat the uploader's fr further down
        let two = AudioStart.Choice(original: "aa", dubs: ["en-GB", "fr"])
        precondition(AudioStart.option(["aa", "en-US", "fr"], original: 0, two) == 2)
        precondition(AudioStart.option(["aa", "en-US", "es"], original: 0, two) == 1, "then a regional one")

        print("AudioStart checks passed")
    }
}

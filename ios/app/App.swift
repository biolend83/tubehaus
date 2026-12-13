import SwiftUI
import TubeHausKit

// The whole app is Kotlin + Compose (TubeHausKit); this only puts it in a window.
@main
struct TubeHausApp: App {
    init() { setUpCommentTranslation() }

    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate

    @StateObject private var bars = Bars()

    var body: some Scene {
        WindowGroup {
            ComposeView(bars: bars).ignoresSafeArea(.all).commentTranslation()
                // in full screen: no clock, date, Wi-Fi and battery over the video, and the home bar fades away
                .statusBarHidden(bars.hidden)
                .persistentSystemOverlays(bars.hidden ? .hidden : .automatic)
                .animation(.easeInOut(duration: 0.2), value: bars.hidden)
                // a link shared to TubeHaus (Share/ShareViewController.swift)
                .onOpenURL { url in
                    guard url.scheme == "tubehaus",
                          let link = URLComponents(url: url, resolvingAgainstBaseURL: false)?
                              .queryItems?.first(where: { $0.name == "url" })?.value
                    else { return }
                    MainKt.openShared(link: link)
                }
                // a video handed over from another iPhone, iPad or Mac (Handoff.kt)
                .onContinueUserActivity("app.tubehaus.watch") { activity in
                    let info = activity.userInfo ?? [:]
                    guard let id = info["id"] as? String else { return }
                    MainKt.handoff(id: id,
                                   seconds: (info["t"] as? NSNumber)?.int64Value ?? 0,
                                   length: (info["len"] as? NSNumber)?.int64Value ?? 0,
                                   title: info["title"] as? String ?? "",
                                   author: info["author"] as? String ?? "")
                }
        }
    }
}

/** whether the app is in full screen (the Kotlin side says so) */
final class Bars: ObservableObject {
    @Published var hidden = false
}

struct ComposeView: UIViewControllerRepresentable {
    let bars: Bars

    func makeUIViewController(context: Context) -> UIViewController {
        MainKt.MainViewController(hideBars: { [bars] on in
            let hide = on.boolValue
            DispatchQueue.main.async {
                if bars.hidden != hide { bars.hidden = hide; turn(sideways: hide) }
            }
        })
    }

    /**
     * iPhone: full screen turns the screen sideways, as YouTube's button does, also with the
     * orientation lock on; leaving it turns it back upright. Not when the phone is already held
     * that way (turning it is what opened full screen then), and not on the iPad, where the video
     * fills the screen either way.
     */
    private func turn(sideways: Bool) {
        guard UIDevice.current.userInterfaceIdiom == .phone,
              let scene = UIApplication.shared.connectedScenes.first(where: { $0 is UIWindowScene }) as? UIWindowScene
        else { return }
        // a video that stands up fills an upright phone best: no turning for it
        if sideways && MainKt.fullscreenUpright() { return }
        if scene.interfaceOrientation.isLandscape == sideways { return }
        scene.requestGeometryUpdate(.iOS(interfaceOrientations: sideways ? .landscapeRight : .portrait)) { _ in }
    }
    func updateUIViewController(_ controller: UIViewController, context: Context) {}
}

/**
 * The quick actions of the app's icon on the home screen (Info.plist: Continue watching, Search, Subscriptions,
 * Downloads): on a cold start they come with the scene's connection, while it runs through the scene delegate.
 */
final class AppDelegate: NSObject, UIApplicationDelegate {
    func application(_ application: UIApplication, configurationForConnecting session: UISceneSession,
                     options: UIScene.ConnectionOptions) -> UISceneConfiguration {
        if let item = options.shortcutItem { MainKt.quickAction(type: item.type) }
        let config = UISceneConfiguration(name: nil, sessionRole: session.role)
        config.delegateClass = QuickActions.self
        return config
    }
}

final class QuickActions: NSObject, UIWindowSceneDelegate {
    func windowScene(_ windowScene: UIWindowScene, performActionFor shortcutItem: UIApplicationShortcutItem,
                     completionHandler: @escaping (Bool) -> Void) {
        MainKt.quickAction(type: shortcutItem.type)
        completionHandler(true)
    }
}

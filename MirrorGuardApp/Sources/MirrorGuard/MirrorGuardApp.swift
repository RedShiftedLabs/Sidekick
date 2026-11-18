import SwiftUI

@main
struct MirrorGuardApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate

    var body: some Scene {
        WindowGroup("MirrorGuard") {
            ContentView()
                .environment(appDelegate.deviceStore)
        }
        .defaultSize(width: 820, height: 560)
        .commands {
            CommandGroup(after: .newItem) {
                Button("Pair New Device…") {
                    appDelegate.openPairingWindow()
                }
                .keyboardShortcut("p", modifiers: [.command, .shift])
            }
        }

        Settings {
            SettingsView()
                .environment(appDelegate.deviceStore)
        }
    }
}

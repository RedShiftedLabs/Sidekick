import AppKit
import SwiftUI
import os

private let log = Logger(subsystem: "com.mirrorguard.mac", category: "appdelegate")

/// Bridges NSApplicationDelegate lifecycle and owns the shared DeviceStore +
/// MenuBarController.  Annotated @Observable so SwiftUI environments can read it.
@Observable
@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {

    let deviceStore = DeviceStore()
    private(set) var menuBarController: MenuBarController?
    private var pairingWindow: NSWindow?

    override init() {
        super.init()
        // Become the app delegate so we receive applicationDidFinishLaunching.
        NSApp?.delegate = self
    }

    nonisolated func applicationDidFinishLaunching(_ notification: Notification) {
        MainActor.assumeIsolated {
            didFinishLaunching()
        }
    }

    private func didFinishLaunching() {
        log.info("MirrorGuard launched as menubar-only agent")
        NSApp.setActivationPolicy(.accessory)
        // Activate menu bar extra.
        menuBarController = MenuBarController(deviceStore: deviceStore)
        // Initial device scan.
        Task {
            await deviceStore.refresh()
        }
    }

    nonisolated func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        // Keep running in menu bar even with no windows open.
        false
    }

    func openPairingWindow() {
        if let w = pairingWindow {
            w.makeKeyAndOrderFront(nil)
            return
        }
        let view = PairingView(onDismiss: { [weak self] in
            self?.pairingWindow?.close()
            self?.pairingWindow = nil
        })
        .environment(deviceStore)
        let hosting = NSHostingController(rootView: view)
        let window = NSWindow(contentViewController: hosting)
        window.title = "Pair New Device"
        window.styleMask = [.titled, .closable, .resizable] as NSWindow.StyleMask
        window.setContentSize(NSSize(width: 560, height: 480))
        window.center()
        pairingWindow = window
        window.makeKeyAndOrderFront(nil)
    }
}

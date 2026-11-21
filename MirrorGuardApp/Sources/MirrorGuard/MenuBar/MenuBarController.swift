import AppKit
import SwiftUI
import os

private let log = Logger(subsystem: "com.mirrorguard.mac", category: "menubar")

/// Owns the NSStatusItem (menu bar extra) and updates it reactively.
@MainActor
final class MenuBarController {

    private let statusItem: NSStatusItem
    private let deviceStore: DeviceStore
    private var menu: NSMenu
    private var activeSession: ConnectionSession?
    private var observationTask: Task<Void, Never>?
    private var mainWindow: NSWindow?

    init(deviceStore: DeviceStore) {
        self.deviceStore = deviceStore
        self.statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        self.menu = NSMenu()

        if let button = statusItem.button {
            button.image = NSImage(systemSymbolName: "iphone.and.arrow.forward",
                                   accessibilityDescription: "MirrorGuard")
            button.image?.isTemplate = true
            button.toolTip = "MirrorGuard"
        }
        statusItem.autosaveName = "MirrorGuard"
        UserDefaults.standard.set(true, forKey: "NSStatusItem Visible MirrorGuard")
        statusItem.isVisible = true
        statusItem.behavior = []
        statusItem.menu = menu
        rebuildMenu()

        // React to device list changes.
        observationTask = Task { [weak self] in
            // Poll for changes — simple approach compatible with main-actor-by-default.
            // In a production app, use Observations{} AsyncSequence when targeting macOS 15+.
            var lastCount = -1
            while !Task.isCancelled {
                await Task.yield()
                let count = self?.deviceStore.devices.count ?? 0
                if count != lastCount {
                    lastCount = count
                    self?.rebuildMenu()
                }
                try? await Task.sleep(for: .seconds(2))
            }
        }
    }

    deinit {
        observationTask?.cancel()
    }

    // MARK: - Menu building

    func rebuildMenu() {
        menu.removeAllItems()

        // Title
        let titleItem = NSMenuItem(title: "MirrorGuard", action: nil, keyEquivalent: "")
        titleItem.isEnabled = false
        titleItem.attributedTitle = NSAttributedString(
            string: "MirrorGuard",
            attributes: [.font: NSFont.systemFont(ofSize: 13, weight: .semibold)]
        )
        menu.addItem(titleItem)
        menu.addItem(.separator())

        // Device quick-connect items
        if deviceStore.devices.isEmpty {
            let noDevices = NSMenuItem(title: "No paired devices", action: nil, keyEquivalent: "")
            noDevices.isEnabled = false
            menu.addItem(noDevices)
        } else {
            for device in deviceStore.devices {
                let item = NSMenuItem(
                    title: device.displayName,
                    action: #selector(connectDevice(_:)),
                    keyEquivalent: ""
                )
                item.target = self
                item.representedObject = device.id
                // Status dot via image
                item.image = statusDot(for: device.reachability)
                menu.addItem(item)
            }
        }

        menu.addItem(.separator())

        // Pair new device
        let pairItem = NSMenuItem(
            title: "Pair New Device…",
            action: #selector(openPairing),
            keyEquivalent: "p"
        )
        pairItem.keyEquivalentModifierMask = [.command, .shift]
        pairItem.target = self
        menu.addItem(pairItem)

        // Open main window
        let openItem = NSMenuItem(
            title: "Open MirrorGuard…",
            action: #selector(openMainWindow),
            keyEquivalent: "o"
        )
        openItem.keyEquivalentModifierMask = [.command]
        openItem.target = self
        menu.addItem(openItem)

        menu.addItem(.separator())

        // Google Account & Cloud Sync
        if let user = AccountStore.shared.currentUser {
            let accountItem = NSMenuItem(
                title: "Signed in: \(user.displayName)",
                action: #selector(openAccount),
                keyEquivalent: ""
            )
            accountItem.image = NSImage(systemSymbolName: "person.crop.circle.badge.checkmark", accessibilityDescription: "Account")
            accountItem.target = self
            menu.addItem(accountItem)

            let cloudItem = NSMenuItem(
                title: "Cloud: \(CloudSyncService.shared.syncState.label)",
                action: #selector(openAccount),
                keyEquivalent: ""
            )
            cloudItem.image = NSImage(systemSymbolName: "icloud.fill", accessibilityDescription: "Cloud Sync")
            cloudItem.target = self
            menu.addItem(cloudItem)
        } else {
            let signInItem = NSMenuItem(
                title: "Sign in with Google…",
                action: #selector(openAccount),
                keyEquivalent: "g"
            )
            signInItem.keyEquivalentModifierMask = [.command, .shift]
            signInItem.image = NSImage(systemSymbolName: "person.crop.circle.badge.plus", accessibilityDescription: "Sign In")
            signInItem.target = self
            menu.addItem(signInItem)
        }

        menu.addItem(.separator())

        // Disconnect active session
        if activeSession?.isRunning == true {
            let disconnectItem = NSMenuItem(
                title: "Disconnect",
                action: #selector(disconnectCurrent),
                keyEquivalent: ""
            )
            disconnectItem.target = self
            menu.addItem(disconnectItem)
            menu.addItem(.separator())
        }

        // Quit
        let quitItem = NSMenuItem(
            title: "Quit MirrorGuard",
            action: #selector(NSApplication.terminate(_:)),
            keyEquivalent: "q"
        )
        quitItem.keyEquivalentModifierMask = [.command]
        menu.addItem(quitItem)
    }

    // MARK: - Actions

    @objc private func connectDevice(_ sender: NSMenuItem) {
        guard let deviceId = sender.representedObject as? Device.ID,
              let device = deviceStore.device(id: deviceId) else { return }
        log.info("Menu bar connect: \(device.displayName, privacy: .public)")
        Task {
            closeMainWindow()
            activeSession?.cancel()
            let session = await deviceStore.connect(device: device)
            activeSession = session
            rebuildMenu()
        }
    }

    func closeMainWindow() {
        mainWindow?.orderOut(nil)
        mainWindow = nil
    }

    @objc private func disconnectCurrent() {
        activeSession?.cancel()
        activeSession = nil
        rebuildMenu()
    }

    @objc private func openPairing() {
        (NSApp.delegate as? AppDelegate)?.openPairingWindow()
        NSApp.activate(ignoringOtherApps: true)
    }

    @objc private func openAccount() {
        (NSApp.delegate as? AppDelegate)?.openAccountWindow()
        NSApp.activate(ignoringOtherApps: true)
    }

    @objc func openMainWindow() {
        NSApp.activate(ignoringOtherApps: true)
        if let window = mainWindow {
            window.makeKeyAndOrderFront(nil)
            return
        }
        let view = ContentView()
            .environment(deviceStore)
        let hosting = NSHostingController(rootView: view)
        let window = NSWindow(contentViewController: hosting)
        window.title = "Phone Mirroring"
        window.styleMask = [.titled, .closable, .miniaturizable, .fullSizeContentView] as NSWindow.StyleMask
        window.titlebarAppearsTransparent = true
        window.titleVisibility = .hidden
        window.isOpaque = false
        window.backgroundColor = .clear
        window.hasShadow = true
        window.setContentSize(NSSize(width: 410, height: 780))
        window.center()
        window.isReleasedWhenClosed = false
        self.mainWindow = window
        window.makeKeyAndOrderFront(nil)
    }

    // MARK: - Helpers

    private func statusDot(for reachability: Device.Reachability) -> NSImage? {
        let size = NSSize(width: 10, height: 10)
        let img = NSImage(size: size, flipped: false) { rect in
            let color: NSColor = switch reachability {
            case .reachable: .systemGreen
            case .unreachable: .systemRed
            case .unknown: .systemGray
            }
            color.setFill()
            NSBezierPath(ovalIn: rect.insetBy(dx: 1, dy: 1)).fill()
            return true
        }
        return img
    }
}

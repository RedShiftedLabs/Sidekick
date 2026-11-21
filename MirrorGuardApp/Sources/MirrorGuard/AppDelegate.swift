import AppKit
import SwiftUI
import os

private let log = Logger(subsystem: "com.mirrorguard.mac", category: "appdelegate")

/// Pure AppKit application entry point and lifecycle manager.
/// Controls window presentation to guarantee a true single-window iPhone Mirroring experience.
@main
@Observable
@MainActor
final class AppDelegate: NSObject, NSApplicationDelegate {

    static func main() {
        let app = NSApplication.shared
        app.setActivationPolicy(.accessory)
        let delegate = AppDelegate()
        app.delegate = delegate
        _ = NSApplicationMain(CommandLine.argc, CommandLine.unsafeArgv)
    }

    let deviceStore = DeviceStore()
    private(set) var menuBarController: MenuBarController?
    private var pairingWindow: NSWindow?
    private var accountWindow: NSWindow?
    private var settingsWindow: NSWindow?

    override init() {
        super.init()
    }

    nonisolated func applicationDidFinishLaunching(_ notification: Notification) {
        MainActor.assumeIsolated {
            didFinishLaunching()
        }
    }

    private func didFinishLaunching() {
        log.info("Phone Mirroring launched")
        setupMainMenu()
        menuBarController = MenuBarController(deviceStore: deviceStore)

        // Initial device scan and direct auto-connect
        Task {
            await deviceStore.refresh()
            if let user = AccountStore.shared.currentUser {
                CloudSyncService.shared.start(user: user)
            }
            // Auto-connect directly to the primary/reachable device (Single-Window Experience)
            if let device = deviceStore.devices.first(where: { $0.reachability == .reachable }) ?? deviceStore.devices.first {
                log.info("Auto-connecting to \(device.displayName)")
                _ = await deviceStore.connect(device: device)
            } else {
                openMainWindow()
            }
        }
    }

    func closeMainWindow() {
        menuBarController?.closeMainWindow()
    }

    func openMainWindow() {
        menuBarController?.openMainWindow()
    }

    nonisolated func applicationShouldHandleReopen(_ sender: NSApplication, hasVisibleWindows flag: Bool) -> Bool {
        MainActor.assumeIsolated {
            if self.deviceStore.activeSession == nil {
                Task {
                    await self.deviceStore.refresh()
                    if let device = self.deviceStore.devices.first(where: { $0.reachability == .reachable }) ?? self.deviceStore.devices.first {
                        _ = await self.deviceStore.connect(device: device)
                    } else {
                        self.openMainWindow()
                    }
                }
            }
        }
        return true
    }

    nonisolated func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool {
        false
    }

    // MARK: - Native macOS Menus (Settings strictly on-demand)

    private func setupMainMenu() {
        let mainMenu = NSMenu()

        // Application Menu
        let appMenuItem = NSMenuItem()
        let appMenu = NSMenu()
        appMenu.addItem(withTitle: "About Phone Mirroring", action: #selector(NSApplication.orderFrontStandardAboutPanel(_:)), keyEquivalent: "")
        appMenu.addItem(.separator())
        let settingsItem = NSMenuItem(title: "Settings…", action: #selector(openSettingsAction), keyEquivalent: ",")
        settingsItem.target = self
        appMenu.addItem(settingsItem)
        appMenu.addItem(.separator())
        appMenu.addItem(withTitle: "Hide Phone Mirroring", action: #selector(NSApplication.hide(_:)), keyEquivalent: "h")
        let hideOthers = NSMenuItem(title: "Hide Others", action: #selector(NSApplication.hideOtherApplications(_:)), keyEquivalent: "h")
        hideOthers.keyEquivalentModifierMask = [.command, .option]
        appMenu.addItem(hideOthers)
        appMenu.addItem(withTitle: "Show All", action: #selector(NSApplication.unhideAllApplications(_:)), keyEquivalent: "")
        appMenu.addItem(.separator())
        appMenu.addItem(withTitle: "Quit Phone Mirroring", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        appMenuItem.submenu = appMenu
        mainMenu.addItem(appMenuItem)

        // Device Menu
        let deviceMenuItem = NSMenuItem()
        let deviceMenu = NSMenu(title: "Device")
        let pairItem = NSMenuItem(title: "Pair New Device…", action: #selector(openPairingAction), keyEquivalent: "p")
        pairItem.keyEquivalentModifierMask = [.command, .shift]
        pairItem.target = self
        deviceMenu.addItem(pairItem)
        let accountItem = NSMenuItem(title: "Google Account & Cloud Sync…", action: #selector(openAccountAction), keyEquivalent: "g")
        accountItem.keyEquivalentModifierMask = [.command, .shift]
        accountItem.target = self
        deviceMenu.addItem(accountItem)
        deviceMenu.addItem(.separator())
        let disconnectItem = NSMenuItem(title: "Disconnect", action: #selector(disconnectAction), keyEquivalent: "d")
        disconnectItem.target = self
        deviceMenu.addItem(disconnectItem)
        deviceMenuItem.submenu = deviceMenu
        mainMenu.addItem(deviceMenuItem)

        // Window Menu
        let windowMenuItem = NSMenuItem()
        let windowMenu = NSMenu(title: "Window")
        windowMenu.addItem(withTitle: "Minimize", action: #selector(NSWindow.miniaturize(_:)), keyEquivalent: "m")
        windowMenu.addItem(withTitle: "Zoom", action: #selector(NSWindow.zoom(_:)), keyEquivalent: "")
        windowMenuItem.submenu = windowMenu
        mainMenu.addItem(windowMenuItem)

        NSApp.mainMenu = mainMenu
    }

    @objc private func openSettingsAction() {
        openSettingsWindow()
    }

    @objc private func openPairingAction() {
        openPairingWindow()
    }

    @objc private func openAccountAction() {
        openAccountWindow()
    }

    @objc private func disconnectAction() {
        deviceStore.disconnect()
    }

    // MARK: - Windows On-Demand

    func openSettingsWindow() {
        if let w = settingsWindow, w.isVisible {
            NSApp.activate(ignoringOtherApps: true)
            w.makeKeyAndOrderFront(nil)
            return
        }
        let view = SettingsView()
            .environment(deviceStore)
        let hosting = NSHostingController(rootView: view)
        let window = NSWindow(contentViewController: hosting)
        window.isReleasedWhenClosed = false
        window.title = "Phone Mirroring Settings"
        window.styleMask = [.titled, .closable, .resizable] as NSWindow.StyleMask
        window.setContentSize(NSSize(width: 580, height: 460))
        window.center()
        settingsWindow = window
        NSApp.activate(ignoringOtherApps: true)
        window.makeKeyAndOrderFront(nil)
    }

    func openAccountWindow() {
        if let w = accountWindow, w.isVisible {
            NSApp.activate(ignoringOtherApps: true)
            w.makeKeyAndOrderFront(nil)
            return
        }
        let view = AccountView()
            .environment(deviceStore)
        let hosting = NSHostingController(rootView: view)
        let window = NSWindow(contentViewController: hosting)
        window.isReleasedWhenClosed = false
        window.title = "Google Account & Cloud Sync"
        window.styleMask = [.titled, .closable, .resizable] as NSWindow.StyleMask
        window.setContentSize(NSSize(width: 540, height: 460))
        window.center()
        accountWindow = window
        NSApp.activate(ignoringOtherApps: true)
        window.makeKeyAndOrderFront(nil)
    }

    func openPairingWindow() {
        if let w = pairingWindow, w.isVisible {
            NSApp.activate(ignoringOtherApps: true)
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
        window.isReleasedWhenClosed = false
        window.title = "Pair New Device"
        window.styleMask = [.titled, .closable, .resizable] as NSWindow.StyleMask
        window.setContentSize(NSSize(width: 560, height: 480))
        window.center()
        pairingWindow = window
        NSApp.activate(ignoringOtherApps: true)
        window.makeKeyAndOrderFront(nil)
    }
}

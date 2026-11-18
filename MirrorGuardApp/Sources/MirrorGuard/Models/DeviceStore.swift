import Foundation
import os

private let log = Logger(subsystem: "com.mirrorguard.mac", category: "devices")

/// Observable view-model that owns the list of paired devices.
/// All mutable state is on the main actor (main-actor-by-default is set in Package.swift).
@Observable
@MainActor
final class DeviceStore {

    // MARK: - Public state (observed by SwiftUI)
    private(set) var devices: [Device] = []
    var selectedDeviceId: Device.ID?
    var showPairing: Bool = false
    var isRefreshing: Bool = false
    var activeSession: ConnectionSession?
    var showLog: Bool = false

    // MARK: - Config root
    static var configRoot: URL {
        URL.homeDirectory.appending(path: ".config/scrcpy-tls", directoryHint: .isDirectory)
    }

    // MARK: - Lookup
    func device(id: Device.ID) -> Device? {
        devices.first { $0.id == id }
    }

    // MARK: - Refresh: scan ~/.config/scrcpy-tls for paired devices
    func refresh() async {
        log.info("Refreshing device list from \(Self.configRoot.path(percentEncoded: false))")

        let root = Self.configRoot
        var loaded: [Device] = []

        // The root directory itself may be a single device.
        if let d = Device.load(from: root) {
            loaded.append(d)
        }

        // Sub-directories are additional paired devices.
        if let entries = try? FileManager.default.contentsOfDirectory(
            at: root,
            includingPropertiesForKeys: [.isDirectoryKey],
            options: .skipsHiddenFiles
        ) {
            for entry in entries.sorted(by: { $0.lastPathComponent < $1.lastPathComponent }) {
                guard (try? entry.resourceValues(forKeys: [.isDirectoryKey]))?.isDirectory == true else { continue }
                if let d = Device.load(from: entry) {
                    loaded.append(d)
                }
            }
        }

        log.info("Found \(loaded.count) paired device(s)")
        devices = loaded

        // Probe reachability in parallel.
        await probeReachability()
    }

    // MARK: - Reachability probe (mDNS + direct connect)
    private func probeReachability() async {
        await withTaskGroup(of: (Device.ID, Device.Reachability).self) { group in
            for device in devices {
                group.addTask {
                    let r = await MdnsProber.probe(device: device)
                    return (device.id, r)
                }
            }
            for await (id, reachability) in group {
                if let idx = devices.firstIndex(where: { $0.id == id }) {
                    devices[idx].reachability = reachability
                }
            }
        }
    }

    // MARK: - Connect
    @discardableResult
    func connect(device: Device) async -> ConnectionSession {
        if let idx = devices.firstIndex(where: { $0.id == device.id }) {
            devices[idx].isConnecting = true
        }
        defer {
            if let idx = devices.firstIndex(where: { $0.id == device.id }) {
                devices[idx].isConnecting = false
            }
        }
        log.info("Launching scrcpy for device \(device.displayName, privacy: .public)")
        let session = await ScrcpyLauncher.launch(device: device)
        return session
    }
}

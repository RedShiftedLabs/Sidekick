import Foundation
import AppKit
import os

private let log = Logger(subsystem: "com.mirrorguard.mac", category: "devices")

/// Observable view-model that owns the list of paired devices.
/// All mutable state is on the main actor (main-actor-by-default is set in Package.swift).
@Observable
@MainActor
final class DeviceStore {

    static let shared = DeviceStore()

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

    // MARK: - Connect & Disconnect
    @discardableResult
    func connect(device: Device) async -> ConnectionSession {
        (NSApp.delegate as? AppDelegate)?.closeMainWindow()
        activeSession?.cancel()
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
        activeSession = session
        Task {
            await session.waitForExit()
            if self.activeSession === session {
                self.activeSession = nil
            }
        }
        return session
    }

    func disconnect() {
        activeSession?.cancel()
        activeSession = nil
    }

    // MARK: - Cloud Discovered Devices
    func updateCloudDevices(_ cloudDevices: [CloudPeerDevice]) {
        for peer in cloudDevices where peer.platform == "android" {
            if let existingIdx = devices.firstIndex(where: { $0.host == peer.ip || $0.mdnsName == peer.spkiSha256 }) {
                devices[existingIdx].reachability = (peer.presence == "online") ? .reachable : .unreachable
            } else {
                let newDevice = Device(
                    id: UUID(),
                    configDir: Self.configRoot,
                    mdnsName: peer.spkiSha256,
                    host: peer.ip.isEmpty ? nil : peer.ip,
                    port: UInt16(peer.port > 0 ? peer.port : 27183),
                    isCloudSynced: true,
                    customName: peer.deviceName
                )
                devices.append(newDevice)
                log.info("Discovered new peer Android device via Cloud Sync: \(peer.deviceName)")
            }

            // Auto-sync connection config for online Android peers
            if peer.presence == "online" && !peer.ip.isEmpty {
                writeCloudDeviceConfig(peer: peer)
            }
        }
    }

    private func writeCloudDeviceConfig(peer: CloudPeerDevice) {
        let configFile = Self.configRoot.appendingPathComponent("config")
        let host = peer.ip
        let port = peer.port > 0 ? peer.port : 27183
        let pin = peer.spkiSha256

        if let existing = try? String(contentsOf: configFile, encoding: .utf8) {
            if existing.contains("host=\(host)") && existing.contains("pin=\(pin)") {
                return
            }
        }

        let certPath = Self.configRoot.appendingPathComponent("client.crt").path
        let keyPath = Self.configRoot.appendingPathComponent("client.key").path
        let bleKeyPath = Self.configRoot.appendingPathComponent("ble.key").path

        var lines: [String] = [
            "# scrcpy pinned mTLS 1.3 client configuration (Cloud Auto-Synced)",
            "host=\(host)",
            "port=\(port)",
        ]
        if !pin.isEmpty {
            lines.append("pin=\(pin)")
        }
        lines.append("cert=\(certPath)")
        lines.append("key=\(keyPath)")
        if FileManager.default.fileExists(atPath: bleKeyPath) {
            lines.append("ble_key=\(bleKeyPath)")
        }
        if !peer.spkiSha256.isEmpty {
            lines.append("mdns_name=\(peer.spkiSha256)")
        }

        let content = lines.joined(separator: "\n") + "\n"
        try? content.write(to: configFile, atomically: true, encoding: .utf8)
        log.info("Auto-synced connection config for \(peer.deviceName) at \(host):\(port)")
    }
}

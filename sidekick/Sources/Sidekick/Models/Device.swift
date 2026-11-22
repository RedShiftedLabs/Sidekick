import Foundation
import SwiftUI

/// A single paired device loaded from ~/.config/scrcpy-tls/.
struct Device: Identifiable, Sendable {
    let id: UUID
    let configDir: URL
    let mdnsName: String?       // e.g. "s-02efe006a3f5c221"
    let host: String?            // from config file "host=" line
    let port: UInt16             // from config file "port=" line, default 27183
    var isCloudSynced: Bool = false
    var customName: String? = nil

    var displayName: String {
        if let custom = customName, !custom.isEmpty {
            return custom
        }
        if let m = mdnsName {
            return m
        }
        if let h = host {
            return h
        }
        return configDir.lastPathComponent
    }

    var reachability: Reachability = .unknown
    var isConnecting: Bool = false

    enum Reachability: Sendable {
        case reachable, unreachable, unknown

        var color: Color {
            switch self {
            case .reachable: .green
            case .unreachable: .red
            case .unknown: .secondary
            }
        }

        var label: String {
            switch self {
            case .reachable: "Reachable"
            case .unreachable: "Unreachable"
            case .unknown: "Status unknown"
            }
        }
    }
}

extension Device {
    /// Parse a device from the scrcpy-tls config file at ~/.config/scrcpy-tls/config.
    static func load(from configDir: URL) -> Device? {
        let configFile = configDir.appendingPathComponent("config")
        guard let raw = try? String(contentsOf: configFile, encoding: .utf8) else {
            return nil
        }

        var host: String?
        var port: UInt16 = 27183
        var mdnsName: String?

        for line in raw.components(separatedBy: "\n") {
            let parts = line.split(separator: "=", maxSplits: 1).map(String.init)
            guard parts.count == 2 else { continue }
            let key = parts[0].trimmingCharacters(in: .whitespaces)
            let value = parts[1].trimmingCharacters(in: .whitespaces)
            switch key {
            case "host":   host = value
            case "port":   port = UInt16(value) ?? 27183
            case "mdns_name": mdnsName = value
            default: break
            }
        }

        // Also check for standalone mdns_name file.
        if mdnsName == nil {
            let mdnsFile = configDir.appendingPathComponent("mdns_name")
            if let raw = try? String(contentsOf: mdnsFile, encoding: .utf8) {
                mdnsName = raw.trimmingCharacters(in: .whitespacesAndNewlines)
            }
        }

        // Need at least a host to be a valid device entry.
        guard host != nil || mdnsName != nil else { return nil }

        return Device(
            id: UUID(),
            configDir: configDir,
            mdnsName: mdnsName,
            host: host,
            port: port
        )
    }
}

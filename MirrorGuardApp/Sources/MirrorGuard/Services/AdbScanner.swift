import Foundation
import os

private let log = Logger(subsystem: "com.mirrorguard.mac", category: "pairing")

struct AdbDevice: Hashable, Sendable {
    let serial: String
    let state: String    // "device", "unauthorized", "offline"
    let model: String?
}

/// Runs `adb devices -l` and parses the result.
enum AdbScanner {

    @concurrent
    static func listDevices() async throws -> [AdbDevice] {
        let output = try await runAdb(args: ["devices", "-l"])
        return parse(output: output)
    }

    // MARK: - Private

    @concurrent
    private static func runAdb(args: [String]) async throws -> String {
        let adb = resolveAdb()
        let process = Process()
        process.executableURL = URL(fileURLWithPath: adb)
        process.arguments = args

        let pipe = Pipe()
        process.standardOutput = pipe
        process.standardError = pipe

        try process.run()
        process.waitUntilExit()

        let data = pipe.fileHandleForReading.readDataToEndOfFile()
        return String(data: data, encoding: .utf8) ?? ""
    }

    private static func resolveAdb() -> String {
        // Common locations for adb on macOS.
        let candidates = [
            "/usr/local/bin/adb",
            "/opt/homebrew/bin/adb",
            "\(ProcessInfo.processInfo.environment["HOME"] ?? "")/Library/Android/sdk/platform-tools/adb",
            "/usr/bin/adb",
            "adb",
        ]
        return candidates.first {
            FileManager.default.isExecutableFile(atPath: $0)
        } ?? "adb"
    }

    static func parse(output: String) -> [AdbDevice] {
        var devices: [AdbDevice] = []
        for line in output.components(separatedBy: "\n").dropFirst() {
            let trimmed = line.trimmingCharacters(in: .whitespaces)
            if trimmed.isEmpty || trimmed.hasPrefix("*") { continue }
            let parts = trimmed.components(separatedBy: .whitespaces)
            guard parts.count >= 2 else { continue }
            let serial = parts[0]
            let state = parts[1]
            // Extract model from "model:Pixel_6a" token if present.
            let model: String? = parts.dropFirst(2)
                .first { $0.hasPrefix("model:") }
                .map { $0.replacingOccurrences(of: "model:", with: "")
                          .replacingOccurrences(of: "_", with: " ") }
            devices.append(AdbDevice(serial: serial, state: state, model: model))
        }
        return devices
    }
}

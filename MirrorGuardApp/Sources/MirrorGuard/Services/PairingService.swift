import Foundation
import os

private let log = Logger(subsystem: "com.mirrorguard.mac", category: "pairing")

/// Runs scripts/scrcpy-tls-pair.sh pair -s <serial> and streams output.
enum PairingService {
    static let shared = PairingService._Shared()

    final class _Shared: Sendable {}
}

extension PairingService._Shared {

    @MainActor
    func pair(serial: String) async -> ConnectionSession {
        let session = ConnectionSession()
        let root = ScrcpyLauncher.workspaceRoot
        let script = root.appending(path: "scripts/scrcpy-tls-pair.sh").path()

        guard FileManager.default.isExecutableFile(atPath: script) else {
            log.error("Pairing script not found at \(script)")
            return session
        }

        log.info("Pairing serial \(serial, privacy: .public)")

        let process = Process()
        process.executableURL = URL(fileURLWithPath: "/bin/bash")
        process.arguments = [script, "pair", "-s", serial]
        process.currentDirectoryURL = root

        var env = ProcessInfo.processInfo.environment
        let home = env["HOME"] ?? NSHomeDirectory()
        env["PATH"] = (env["PATH"] ?? "/usr/local/bin:/usr/bin:/bin") + ":/opt/homebrew/bin:\(home)/Library/Android/sdk/platform-tools"
        if env["JAVA_HOME"] == nil {
            env["JAVA_HOME"] = "/opt/homebrew/opt/openjdk@17"
        }
        if env["ANDROID_HOME"] == nil {
            env["ANDROID_HOME"] = "\(home)/Library/Android/sdk"
        }
        process.environment = env

        let stdoutPipe = Pipe()
        let stderrPipe = Pipe()
        process.standardOutput = stdoutPipe
        process.standardError = stderrPipe

        do {
            try process.run()
            session.start(process: process, outputPipe: stdoutPipe, errorPipe: stderrPipe)
        } catch {
            log.error("Failed to launch pairing script: \(error)")
        }
        return session
    }
}

/// A pairing session reuses ConnectionSession (same process + log streaming).
typealias PairingSession = ConnectionSession

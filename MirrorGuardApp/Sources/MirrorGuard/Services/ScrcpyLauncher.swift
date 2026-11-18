import Foundation
import os

private let log = Logger(subsystem: "com.mirrorguard.mac", category: "connection")

/// Launches the compiled scrcpy binary (or ./run build) for a device.
enum ScrcpyLauncher {

    /// Returns the workspace root (parent of MirrorGuardApp/).
    static var workspaceRoot: URL {
        // Bundle is at MirrorGuardApp/.build/…/MirrorGuard
        // We navigate up to the workspace root.
        var url = Bundle.main.bundleURL
        // Walk up until we find the "run" script or hit root.
        for _ in 0..<10 {
            if FileManager.default.fileExists(atPath: url.appending(path: "run").path()) {
                return url
            }
            url = url.deletingLastPathComponent()
        }
        // Fallback: current working directory.
        return URL(fileURLWithPath: FileManager.default.currentDirectoryPath)
    }

    @MainActor
    static func launch(device: Device) async -> ConnectionSession {
        let session = ConnectionSession()
        let root = workspaceRoot

        // Build scrcpy args.
        let turnScreenOff = UserDefaults.standard.object(forKey: "turn_screen_off") as? Bool ?? true
        let extraArgs = UserDefaults.standard.string(forKey: "extra_scrcpy_args") ?? ""
        let binaryOverride = UserDefaults.standard.string(forKey: "scrcpy_binary_override") ?? ""

        var args: [String]
        let executable: String

        if !binaryOverride.isEmpty {
            executable = binaryOverride
            args = []
        } else {
            // Use ./run build --tls-p2p [--turn-screen-off]
            executable = root.appending(path: "run").path()
            args = ["build", "--tls-p2p"]
        }

        if turnScreenOff {
            args.append("--turn-screen-off")
        }
        if !extraArgs.isEmpty {
            args.append(contentsOf: extraArgs.components(separatedBy: " ").filter { !$0.isEmpty })
        }

        log.info("Launching: \(executable) \(args.joined(separator: " "), privacy: .public)")

        let process = Process()
        process.executableURL = URL(fileURLWithPath: executable)
        process.arguments = args
        process.currentDirectoryURL = root

        // Inherit environment so ADB, PATH etc. are available.
        var env = ProcessInfo.processInfo.environment
        // Point SCRCPY_SERVER_PATH at the build output.
        env["SCRCPY_SERVER_PATH"] = root.appending(path: "build/server/scrcpy-server").path()
        env["SCRCPY_ICON_DIR"] = root.appending(path: "app/data").path()
        process.environment = env

        let stdoutPipe = Pipe()
        let stderrPipe = Pipe()
        process.standardOutput = stdoutPipe
        process.standardError = stderrPipe

        do {
            try process.run()
            session.start(process: process, outputPipe: stdoutPipe, errorPipe: stderrPipe)
        } catch {
            log.error("Failed to launch scrcpy: \(error)")
            // Inject error as a log line.
            Task { @MainActor in
                session.start(process: process, outputPipe: stdoutPipe, errorPipe: stderrPipe)
            }
        }

        return session
    }
}

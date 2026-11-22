import Foundation
import os

private let log = Logger(subsystem: "com.mirrorguard.mac", category: "connection")

/// Launches the compiled scrcpy binary for a device.
enum ScrcpyLauncher {

    /// Returns the workspace root (parent of MirrorGuardApp/).
    static var workspaceRoot: URL {
        // First check bundle URL after resolving symlinks
        var url = Bundle.main.bundleURL.resolvingSymlinksInPath()
        for _ in 0..<10 {
            let candidateBin = url.appending(path: "build/app/scrcpy")
            let candidateRun = url.appending(path: "run")
            if FileManager.default.fileExists(atPath: candidateBin.path(percentEncoded: false)) ||
               FileManager.default.fileExists(atPath: candidateRun.path(percentEncoded: false)) {
                return url
            }
            url = url.deletingLastPathComponent()
        }

        // Well-known repository locations
        let fallback = "/Users/redshifted/Downloads/scrcpy-master 3"
        if FileManager.default.fileExists(atPath: "\(fallback)/build/app/scrcpy") {
            return URL(fileURLWithPath: fallback)
        }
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
        let profile = UserDefaults.standard.string(forKey: "streaming_profile") ?? "low_latency"

        var args: [String] = []
        let executable: String

        let bundleBin = Bundle.main.bundleURL.appending(path: "Contents/MacOS/scrcpy").path(percentEncoded: false)
        let defaultBin = root.appending(path: "build/app/scrcpy").path(percentEncoded: false)
        if !binaryOverride.isEmpty {
            executable = binaryOverride
        } else if FileManager.default.isExecutableFile(atPath: bundleBin) {
            executable = bundleBin
            args.append("--tls")
        } else if FileManager.default.isExecutableFile(atPath: defaultBin) {
            executable = defaultBin
            args.append("--tls")
        } else {
            executable = root.appending(path: "run").path(percentEncoded: false)
            args.append(contentsOf: ["build", "--tls"])
        }

        // Set phone window title for top floating hover bar
        args.append("--window-title=\(device.displayName)")

        // Apply low-latency tuning options
        switch profile {
        case "native":
            args.append(contentsOf: [
                "--video-buffer=25",
                "--audio-buffer=80",
                "--audio-output-buffer=20",
                "--max-fps=60"
            ])
        case "custom":
            let customSize = UserDefaults.standard.integer(forKey: "custom_max_size")
            if customSize > 0 {
                args.append("--max-size=\(customSize)")
            }
            let customAudioBuf = UserDefaults.standard.integer(forKey: "custom_audio_buffer")
            let audioBuf = customAudioBuf > 0 ? customAudioBuf : 80
            args.append("--audio-buffer=\(audioBuf)")
            args.append("--audio-output-buffer=20")
            let customBitrate = UserDefaults.standard.string(forKey: "custom_bitrate") ?? ""
            if !customBitrate.isEmpty {
                args.append("--video-bit-rate=\(customBitrate)")
            }
            let customFps = UserDefaults.standard.integer(forKey: "custom_max_fps")
            if customFps > 0 {
                args.append("--max-fps=\(customFps)")
            }
            args.append("--video-buffer=25")
        default: // "low_latency" (Recommended default)
            args.append(contentsOf: [
                "--max-size=1920",
                "--video-buffer=25",
                "--audio-buffer=80",
                "--audio-output-buffer=20",
                "--max-fps=60"
            ])
        }

        if turnScreenOff {
            args.append("--turn-screen-off")
        }
        if !extraArgs.isEmpty {
            args.append(contentsOf: extraArgs.components(separatedBy: " ").filter { !$0.isEmpty })
        }

        log.info("Launching scrcpy: \(executable, privacy: .public) \(args.joined(separator: " "), privacy: .public)")

        let process = Process()
        process.executableURL = URL(fileURLWithPath: executable)
        process.arguments = args
        process.currentDirectoryURL = root

        var env = ProcessInfo.processInfo.environment
        let bundleServer = Bundle.main.bundleURL.appending(path: "Contents/Resources/scrcpy-server").path(percentEncoded: false)
        let defaultServer = root.appending(path: "build/server/scrcpy-server").path(percentEncoded: false)
        env["SCRCPY_SERVER_PATH"] = FileManager.default.fileExists(atPath: bundleServer) ? bundleServer : defaultServer
        env["SCRCPY_ICON_DIR"] = root.appending(path: "app/data").path(percentEncoded: false)
        env["SDL_MAC_BACKGROUND_APP"] = "1"
        let home = env["HOME"] ?? NSHomeDirectory()
        env["PATH"] = (env["PATH"] ?? "/usr/local/bin:/usr/bin:/bin") + ":/opt/homebrew/bin:\(home)/Library/Android/sdk/platform-tools"
        process.environment = env

        let stdoutPipe = Pipe()
        let stderrPipe = Pipe()
        process.standardOutput = stdoutPipe
        process.standardError = stderrPipe

        do {
            try process.run()
            session.start(process: process, outputPipe: stdoutPipe, errorPipe: stderrPipe)
        } catch {
            log.error("Failed to launch scrcpy: \(error, privacy: .public)")
        }

        return session
    }
}

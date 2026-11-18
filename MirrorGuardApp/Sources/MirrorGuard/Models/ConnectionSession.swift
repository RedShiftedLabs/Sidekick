import Foundation
import os

private let log = Logger(subsystem: "com.mirrorguard.mac", category: "connection")

/// A single log line from a process's stdout/stderr.
struct LogLine: Identifiable, Sendable {
    let id = UUID()
    let text: String
    let isError: Bool
}

/// Tracks the lifecycle of a running scrcpy (or pairing) process.
@Observable
@MainActor
final class ConnectionSession {

    private(set) var logLines: [LogLine] = []
    private(set) var isRunning = false
    private(set) var exitError: String?

    private var task: Task<Void, Never>?
    private var process: Process?

    init() {}

    func start(process: Process, outputPipe: Pipe, errorPipe: Pipe) {
        isRunning = true
        self.process = process

        task = Task { [weak self] in
            await withTaskGroup(of: Void.self) { group in
                group.addTask { [weak self] in
                    await self?.stream(pipe: outputPipe, isError: false)
                }
                group.addTask { [weak self] in
                    await self?.stream(pipe: errorPipe, isError: true)
                }
            }
            guard let self else { return }
            let status = process.terminationStatus
            if status != 0 {
                exitError = "Process exited with status \(status)"
                log.error("scrcpy exited with status \(status)")
            } else {
                log.info("scrcpy exited cleanly")
            }
            isRunning = false
        }
    }

    func cancel() {
        process?.terminate()
        task?.cancel()
        isRunning = false
    }

    func waitForExit() async {
        // Wait until isRunning becomes false.
        while isRunning {
            try? await Task.sleep(for: .milliseconds(100))
        }
    }

    // MARK: - Private

    @concurrent
    private func stream(pipe: Pipe, isError: Bool) async {
        let handle = pipe.fileHandleForReading
        while !Task.isCancelled {
            let data = handle.availableData
            if data.isEmpty { break }
            if let text = String(data: data, encoding: .utf8), !text.isEmpty {
                let lines = text.components(separatedBy: "\n").filter { !$0.isEmpty }
                let logEntries = lines.map { LogLine(text: $0, isError: isError) }
                await MainActor.run {
                    self.logLines.append(contentsOf: logEntries)
                    // Cap log at 2000 lines to avoid unbounded growth.
                    if self.logLines.count > 2000 {
                        self.logLines.removeFirst(self.logLines.count - 2000)
                    }
                }
            }
        }
    }
}

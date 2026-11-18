import Foundation
import os
import Network

private let log = Logger(subsystem: "com.mirrorguard.mac", category: "devices")

private actor ProbeSession {
    private var isResumed = false
    private let continuation: CheckedContinuation<Device.Reachability, Never>
    private var connection: NWConnection?

    init(continuation: CheckedContinuation<Device.Reachability, Never>) {
        self.continuation = continuation
    }

    func setConnection(_ conn: NWConnection) {
        self.connection = conn
    }

    func finish(with result: Device.Reachability) {
        guard !isResumed else { return }
        isResumed = true
        connection?.cancel()
        continuation.resume(returning: result)
    }
}

/// Probes a device's reachability via mDNS or direct TCP connect.
enum MdnsProber {

    /// Returns `.reachable` if the device answers a TCP connect within 2 s.
    static func probe(device: Device) async -> Device.Reachability {
        guard !Task.isCancelled else { return .unknown }

        // Resolve host: prefer mdns_name.local, fallback to config host.
        let host: String
        if let m = device.mdnsName {
            host = m.hasSuffix(".local") ? m : "\(m).local"
        } else if let h = device.host {
            host = h
        } else {
            return .unknown
        }

        let port = NWEndpoint.Port(integerLiteral: device.port)
        let endpoint = NWEndpoint.hostPort(
            host: NWEndpoint.Host(host),
            port: port
        )

        return await withCheckedContinuation { continuation in
            let session = ProbeSession(continuation: continuation)
            let connection = NWConnection(to: endpoint, using: .tcp)
            let queue = DispatchQueue(label: "com.mirrorguard.probe.\(device.id)")

            Task {
                await session.setConnection(connection)
            }

            connection.stateUpdateHandler = { state in
                Task {
                    switch state {
                    case .ready:
                        await session.finish(with: .reachable)
                    case .failed, .cancelled:
                        await session.finish(with: .unreachable)
                    default:
                        break
                    }
                }
            }

            connection.start(queue: queue)

            Task {
                try? await Task.sleep(for: .seconds(2))
                await session.finish(with: .unreachable)
            }
        }
    }
}

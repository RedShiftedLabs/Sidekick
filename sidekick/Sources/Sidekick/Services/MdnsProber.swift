import Foundation
import os
import Network

private let log = Logger(subsystem: "com.sidekick.mac", category: "devices")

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

/// Probes a device's reachability via direct TCP connect or mDNS.
enum MdnsProber {

    /// Returns `.reachable` if the device answers a TCP connect within 2 s or is online via Tier 3 WebRTC Cloud.
    static func probe(device: Device) async -> Device.Reachability {
        guard !Task.isCancelled else { return .unknown }

        // Tier 1: Check USB loopback first (instant: < 1 ms)
        let loopbackResult = await probeEndpoint(host: "127.0.0.1", port: device.port, deviceId: device.id)
        if loopbackResult == .reachable {
            return .reachable
        }

        var candidateHosts: [String] = []
        // Tier 2 & direct LAN: direct IP host or mDNS
        if let h = device.host, !h.isEmpty && h != "127.0.0.1" {
            candidateHosts.append(h)
        }
        if let m = device.mdnsName, !m.isEmpty {
            candidateHosts.append(m.hasSuffix(".local") ? m : "\(m).local")
        }

        for host in candidateHosts {
            let result = await probeEndpoint(host: host, port: device.port, deviceId: device.id)
            if result == .reachable {
                return .reachable
            }
        }

        // Tier 3: If device is active on CloudSync, it is reachable over STUN WebRTC DataChannel
        if device.isCloudSynced {
            return .reachable
        }

        return .unreachable
    }

    private static func probeEndpoint(host: String, port: UInt16, deviceId: Device.ID) async -> Device.Reachability {
        guard let endpointPort = NWEndpoint.Port(rawValue: port) else { return .unknown }
        let endpoint = NWEndpoint.hostPort(
            host: NWEndpoint.Host(host),
            port: endpointPort
        )

        return await withCheckedContinuation { continuation in
            let session = ProbeSession(continuation: continuation)
            let connection = NWConnection(to: endpoint, using: .tcp)
            let queue = DispatchQueue(label: "com.sidekick.probe.\(deviceId).\(host)")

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

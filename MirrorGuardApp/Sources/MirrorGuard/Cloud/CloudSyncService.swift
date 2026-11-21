import Foundation
import CryptoKit
import os

private let log = Logger(subsystem: "com.mirrorguard.mac", category: "cloud")

public struct CloudPeerDevice: Identifiable, Sendable, Codable {
    public var id: String { deviceId }
    public let deviceId: String
    public let userId: String
    public let deviceName: String
    public let platform: String
    public let spkiSha256: String
    public let ip: String
    public let port: Int
    public let presence: String
    public let lastHeartbeatMs: Int64
}

public enum CloudSyncState: Sendable {
    case disabled
    case connecting
    case synced(peerCount: Int)
    case offline
    case error(String)

    public var label: String {
        switch self {
        case .disabled: return "Inactive"
        case .connecting: return "Connecting..."
        case .synced(let count): return "Synced • \(count) Peer(s)"
        case .offline: return "Cloud Offline (Local mTLS Active)"
        case .error(let msg): return "Error: \(msg)"
        }
    }
}

@Observable
@MainActor
public final class CloudSyncService {

    public static let shared = CloudSyncService()

    public private(set) var syncState: CloudSyncState = .disabled
    public private(set) var peerDevices: [CloudPeerDevice] = []

    private var heartbeatTask: Task<Void, Never>?
    private var accountStore: AccountStore = AccountStore.shared
    private let deviceId: String

    public var backendUrl: String {
        get { UserDefaults.standard.string(forKey: "cloud_sync_backend_url") ?? "mock://mirrorguard-cloud.local" }
        set { UserDefaults.standard.set(newValue.trimmingCharacters(in: .whitespaces), forKey: "cloud_sync_backend_url") }
    }

    public var apiKey: String {
        get { UserDefaults.standard.string(forKey: "cloud_sync_api_key") ?? "" }
        set { UserDefaults.standard.set(newValue.trimmingCharacters(in: .whitespaces), forKey: "cloud_sync_api_key") }
    }

    public init() {
        if let storedId = UserDefaults.standard.string(forKey: "cloud_sync_device_id") {
            self.deviceId = storedId
        } else {
            let newId = "mac-" + UUID().uuidString
            UserDefaults.standard.set(newId, forKey: "cloud_sync_device_id")
            self.deviceId = newId
        }
    }

    public func start(user: UserProfile) {
        heartbeatTask?.cancel()
        heartbeatTask = Task { [weak self] in
            guard let self = self else { return }
            log.info("Starting Cloud Sync for \(user.email)")
            self.syncState = .connecting

            while !Task.isCancelled {
                await self.performSyncCycle(user: user)
                try? await Task.sleep(for: .seconds(30))
            }
        }
    }

    public func stop() {
        heartbeatTask?.cancel()
        heartbeatTask = nil
        self.syncState = .disabled
        self.peerDevices = []
        log.info("Stopped Cloud Sync")
    }

    private func performSyncCycle(user: UserProfile) async {
        let spki = localClientSpki()
        let deviceName = Host.current().localizedName ?? "MacBook"

        let myDevice = CloudPeerDevice(
            deviceId: deviceId,
            userId: user.uid,
            deviceName: deviceName,
            platform: "macos",
            spkiSha256: spki,
            ip: "127.0.0.1",
            port: 0,
            presence: "online",
            lastHeartbeatMs: Int64(Date().timeIntervalSince1970 * 1000)
        )

        do {
            try await publishDevice(myDevice)
            let peers = try await fetchPeers(userId: user.uid)
            self.peerDevices = peers
            self.syncState = .synced(peerCount: peers.count)

            // Notify DeviceStore with cloud-discovered peers
            DeviceStore.shared.updateCloudDevices(peers)
        } catch {
            log.warning("Cloud Sync cycle warning: \(error.localizedDescription)")
            self.syncState = .offline
        }
    }

    private func publishDevice(_ device: CloudPeerDevice) async throws {
        if backendUrl.starts(with: "mock://") || backendUrl.isEmpty {
            // Dev/Mock local mode: persist to local cache
            if let data = try? JSONEncoder().encode(device) {
                UserDefaults.standard.set(data, forKey: "mock_cloud_device_\(device.deviceId)")
            }
            return
        }

        guard let url = URL(string: "\(backendUrl)/rest/v1/devices") else { return }
        var request = URLRequest(url: url)
        request.httpMethod = "POST"
        request.setValue("application/json", forHTTPHeaderField: "Content-Type")
        request.setValue("resolution=merge-duplicates", forHTTPHeaderField: "Prefer")
        if !apiKey.isEmpty {
            request.setValue(apiKey, forHTTPHeaderField: "apikey")
            request.setValue("Bearer \(apiKey)", forHTTPHeaderField: "Authorization")
        }
        request.httpBody = try JSONEncoder().encode(device)

        let (_, response) = try await URLSession.shared.data(for: request)
        if let http = response as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
            throw NSError(domain: "CloudSync", code: http.statusCode, userInfo: [NSLocalizedDescriptionKey: "HTTP \(http.statusCode)"])
        }
    }

    private func fetchPeers(userId: String) async throws -> [CloudPeerDevice] {
        if backendUrl.starts(with: "mock://") || backendUrl.isEmpty {
            return loadMockPeers(userId: userId)
        }

        guard let url = URL(string: "\(backendUrl)/rest/v1/devices?user_id=eq.\(userId)&device_id=neq.\(deviceId)") else {
            return []
        }
        var request = URLRequest(url: url)
        request.httpMethod = "GET"
        if !apiKey.isEmpty {
            request.setValue(apiKey, forHTTPHeaderField: "apikey")
            request.setValue("Bearer \(apiKey)", forHTTPHeaderField: "Authorization")
        }

        let (data, response) = try await URLSession.shared.data(for: request)
        if let http = response as? HTTPURLResponse, !(200...299).contains(http.statusCode) {
            throw NSError(domain: "CloudSync", code: http.statusCode, userInfo: [NSLocalizedDescriptionKey: "HTTP \(http.statusCode)"])
        }

        return try JSONDecoder().decode([CloudPeerDevice].self, from: data)
    }

    private func loadMockPeers(userId: String) -> [CloudPeerDevice] {
        // Read local paired config if available to mock Android peer
        let configRoot = DeviceStore.configRoot
        var peers: [CloudPeerDevice] = []
        if let d = Device.load(from: configRoot), let host = d.host {
            peers.append(CloudPeerDevice(
                deviceId: "android-pixel6a",
                userId: userId,
                deviceName: "Google Pixel 6a (Cloud Auto-Discovered)",
                platform: "android",
                spkiSha256: d.mdnsName ?? "server-spki",
                ip: host,
                port: Int(d.port),
                presence: "online",
                lastHeartbeatMs: Int64(Date().timeIntervalSince1970 * 1000)
            ))
        }
        return peers
    }

    private func localClientSpki() -> String {
        let certPath = DeviceStore.configRoot.appendingPathComponent("client.crt")
        guard let data = try? Data(contentsOf: certPath) else { return "" }
        let hash = SHA256.hash(data: data)
        return hash.map { String(format: "%02x", $0) }.joined()
    }
}

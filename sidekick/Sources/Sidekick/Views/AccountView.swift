import SwiftUI

public struct AccountView: View {
    @Environment(DeviceStore.self) private var deviceStore
    private var accountStore: AccountStore { AccountStore.shared }
    private var cloudSync: CloudSyncService { CloudSyncService.shared }

    private var emailBinding: Binding<String> {
        Binding(
            get: { accountStore.emailInput },
            set: { accountStore.emailInput = $0 }
        )
    }

    public init() {}

    public var body: some View {
        VStack(spacing: 24) {
            if let user = accountStore.currentUser {
                VStack(spacing: 16) {
                    // Profile Header
                    HStack(spacing: 16) {
                        ZStack {
                            Circle()
                                .fill(Color.accentColor.opacity(0.15))
                                .frame(width: 56, height: 56)
                            Text(user.displayName.prefix(1).uppercased())
                                .font(.system(size: 24, weight: .bold))
                                .foregroundStyle(Color.accentColor)
                        }

                        VStack(alignment: .leading, spacing: 4) {
                            Text(user.displayName)
                                .font(.title3.weight(.semibold))
                            Text(user.email)
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }

                        Spacer()

                        Button(role: .destructive, action: {
                            cloudSync.stop()
                            accountStore.signOut()
                        }) {
                            Text("Sign Out")
                        }
                        .buttonStyle(.bordered)
                    }
                    .padding()
                    .background(Color(nsColor: .controlBackgroundColor))
                    .clipShape(RoundedRectangle(cornerRadius: 12))

                    // Cloud Sync Status Card
                    VStack(alignment: .leading, spacing: 12) {
                        HStack {
                            Label("Cloud Sync Status", systemImage: "icloud.fill")
                                .font(.headline)
                            Spacer()
                            HStack(spacing: 6) {
                                Circle()
                                    .fill(statusColor(cloudSync.syncState))
                                    .frame(width: 8, height: 8)
                                Text(cloudSync.syncState.label)
                                    .font(.caption.weight(.medium))
                                    .foregroundStyle(.secondary)
                            }
                        }

                        Divider()

                        LabeledContent("Sync Backend") {
                            Text(cloudSync.backendUrl)
                                .font(.system(.caption, design: .monospaced))
                                .foregroundStyle(.secondary)
                        }

                        if !cloudSync.peerDevices.isEmpty {
                            VStack(alignment: .leading, spacing: 8) {
                                Text("Discovered Cloud Peers (\(cloudSync.peerDevices.count))")
                                    .font(.caption.weight(.semibold))
                                    .foregroundStyle(.secondary)

                                ForEach(cloudSync.peerDevices) { peer in
                                    HStack {
                                        Image(systemName: peer.platform == "android" ? "phone.fill" : "laptopcomputer")
                                            .foregroundStyle(.secondary)
                                        Text(peer.deviceName)
                                            .font(.body)
                                        Spacer()
                                        Text(peer.ip.isEmpty ? "Direct" : peer.ip)
                                            .font(.caption.monospaced())
                                            .foregroundStyle(.secondary)
                                        Circle()
                                            .fill(peer.presence == "online" ? Color.green : Color.gray)
                                            .frame(width: 6, height: 6)
                                    }
                                    .padding(.vertical, 2)
                                }
                            }
                        }
                    }
                    .padding()
                    .background(Color(nsColor: .controlBackgroundColor))
                    .clipShape(RoundedRectangle(cornerRadius: 12))
                }
            } else {
                // Not Signed In
                VStack(spacing: 20) {
                    Image(systemName: "person.crop.circle.badge.plus")
                        .font(.system(size: 64))
                        .foregroundStyle(.tint)

                    VStack(spacing: 8) {
                        Text("Connect Google Account")
                            .font(.title2.weight(.bold))
                        Text("Connect your Google Account to automatically synchronize public keys and discover devices on your local network without USB cables.")
                            .font(.body)
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.center)
                            .frame(maxWidth: 440)
                    }

                    if let error = accountStore.lastError {
                        Text(error)
                            .font(.caption)
                            .foregroundStyle(.red)
                    }

                    VStack(spacing: 12) {
                        HStack {
                            Image(systemName: "envelope.fill")
                                .foregroundStyle(.secondary)
                            TextField("Enter Google Email (e.g. user@gmail.com)", text: emailBinding)
                                .textFieldStyle(.plain)
                                .onSubmit {
                                    let email = accountStore.emailInput.trimmingCharacters(in: .whitespaces)
                                    if !email.isEmpty {
                                        accountStore.signInWithGoogle(email: email)
                                    }
                                }
                        }
                        .padding(10)
                        .background(Color(nsColor: .textBackgroundColor))
                        .clipShape(RoundedRectangle(cornerRadius: 8))
                        .overlay(RoundedRectangle(cornerRadius: 8).stroke(Color.secondary.opacity(0.3), lineWidth: 1))
                        .frame(maxWidth: 360)

                        HStack(spacing: 12) {
                            Button(action: {
                                let email = accountStore.emailInput.trimmingCharacters(in: .whitespaces)
                                if !email.isEmpty {
                                    accountStore.signInWithGoogle(email: email)
                                } else {
                                    accountStore.signInWithGoogle(email: "pixel6a.user@gmail.com")
                                }
                            }) {
                                HStack(spacing: 6) {
                                    Image(systemName: "person.badge.key.fill")
                                    Text("Sign In with Google Account")
                                }
                                .frame(minWidth: 200)
                            }
                            .buttonStyle(.borderedProminent)
                            .controlSize(.large)

                            Button(action: {
                                Task {
                                    await accountStore.signIn()
                                    if let user = accountStore.currentUser {
                                        cloudSync.start(user: user)
                                    }
                                }
                            }) {
                                HStack(spacing: 6) {
                                    if accountStore.isAuthenticating {
                                        ProgressView()
                                            .controlSize(.small)
                                    } else {
                                        Image(systemName: "globe")
                                    }
                                    Text("Browser OAuth")
                                }
                            }
                            .buttonStyle(.bordered)
                            .controlSize(.large)
                            .disabled(accountStore.isAuthenticating)
                        }
                    }
                }
                .padding(32)
                .frame(maxWidth: .infinity)
                .background(Color(nsColor: .controlBackgroundColor))
                .clipShape(RoundedRectangle(cornerRadius: 16))
            }
        }
        .padding(20)
        .onAppear {
            if let user = accountStore.currentUser {
                cloudSync.start(user: user)
            }
        }
    }

    private func statusColor(_ state: CloudSyncState) -> Color {
        switch state {
        case .synced: return .green
        case .connecting: return .orange
        case .offline, .disabled: return .gray
        case .error: return .red
        }
    }
}

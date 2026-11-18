import SwiftUI

/// Full detail view for a selected device: status, connect/disconnect, log.
struct DeviceDetailView: View {
    let device: Device
    @Environment(DeviceStore.self) private var store

    private var isConnected: Bool { store.activeSession?.isRunning == true }

    var body: some View {
        VStack(spacing: 0) {
            // Header
            VStack(spacing: 8) {
                Image(systemName: "iphone")
                    .font(.system(size: 56, weight: .light))
                    .foregroundStyle(.primary)

                Text(device.displayName)
                    .font(.system(.title, weight: .semibold))
                    .tracking(-0.5)

                HStack(spacing: 6) {
                    Circle()
                        .fill(device.reachability.color)
                        .frame(width: 8, height: 8)
                    Text(device.reachability.label)
                        .font(.system(.subheadline))
                        .foregroundStyle(.secondary)
                }

                if let host = device.host {
                    Text(host)
                        .font(.system(.caption, design: .monospaced))
                        .foregroundStyle(.tertiary)
                }
            }
            .padding(.top, 40)
            .padding(.bottom, 32)

            Divider()

            // Connection controls
            VStack(spacing: 16) {
                if let session = store.activeSession {
                    ConnectionStatusView(session: session)
                }

                HStack(spacing: 12) {
                    if isConnected {
                        Button(role: .destructive) {
                            disconnect()
                        } label: {
                            Label("Disconnect", systemImage: "stop.circle.fill")
                                .frame(minWidth: 140)
                        }
                        .buttonStyle(.bordered)
                        .controlSize(.large)
                    } else {
                        Button {
                            connect()
                        } label: {
                            Label("Connect", systemImage: "play.fill")
                                .frame(minWidth: 140)
                        }
                        .buttonStyle(.borderedProminent)
                        .controlSize(.large)
                        .disabled(device.isConnecting)
                    }

                    Button {
                        withAnimation(.spring(duration: 0.3, bounce: 0)) {
                            store.showLog.toggle()
                        }
                    } label: {
                        Label(store.showLog ? "Hide Log" : "Show Log",
                              systemImage: store.showLog ? "chevron.down.circle" : "text.alignleft")
                    }
                    .buttonStyle(.bordered)
                    .controlSize(.large)
                }
            }
            .padding(24)

            if store.showLog, let session = store.activeSession {
                Divider()
                ConnectionLogView(session: session)
                    .transition(.move(edge: .bottom).combined(with: .opacity))
            }

            Spacer()
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .onDisappear {
            // Don't auto-disconnect on navigation — keep session alive.
        }
    }

    private func connect() {
        Task {
            let s = await store.connect(device: device)
            store.activeSession = s
        }
    }

    private func disconnect() {
        store.activeSession?.cancel()
        store.activeSession = nil
    }
}

import SwiftUI

@Observable
@MainActor
final class ContentViewModel {
    var isConnecting = false
    var turnScreenOff: Bool {
        get { UserDefaults.standard.object(forKey: "turn_screen_off") as? Bool ?? true }
        set { UserDefaults.standard.set(newValue, forKey: "turn_screen_off") }
    }
    var streamingProfile: String {
        get { UserDefaults.standard.string(forKey: "streaming_profile") ?? "low_latency" }
        set { UserDefaults.standard.set(newValue, forKey: "streaming_profile") }
    }
}

/// Primary Phone Mirroring Standby & Launch View.
/// Formatted as a sleek smartphone frame matching Apple's iPhone Mirroring aesthetic.
struct ContentView: View {
    @Environment(DeviceStore.self) private var store
    var vm = ContentViewModel()

    private var activeDevice: Device? {
        if let id = store.selectedDeviceId, let d = store.device(id: id) {
            return d
        }
        return store.devices.first(where: { $0.reachability == .reachable }) ?? store.devices.first
    }

    var body: some View {
        @Bindable var vm = vm
        ZStack {
            // Background backdrop
            Color(nsColor: .windowBackgroundColor)
                .ignoresSafeArea()

            // Phone Chassis Mockup
            VStack(spacing: 0) {
                // Top phone speaker notch & status bar
                HStack {
                    HStack(spacing: 5) {
                        Image(systemName: "lock.shield.fill")
                            .font(.system(size: 11))
                            .foregroundStyle(.green)
                        Text("mTLS 1.3")
                            .font(.system(size: 10, weight: .semibold))
                            .foregroundStyle(.secondary)
                    }

                    Spacer()

                    // Phone speaker ear-piece pill
                    Capsule()
                        .fill(Color(white: 0.28))
                        .frame(width: 48, height: 4)

                    Spacer()

                    // Settings / Menu trigger
                    Menu {
                        Button("Settings…") {
                            (NSApp.delegate as? AppDelegate)?.openSettingsWindow()
                        }
                        Button("Pair New Device…") {
                            (NSApp.delegate as? AppDelegate)?.openPairingWindow()
                        }
                        Button("Google Account & Cloud Sync…") {
                            (NSApp.delegate as? AppDelegate)?.openAccountWindow()
                        }
                        Divider()
                        Button("Refresh Devices") {
                            Task { await store.refresh() }
                        }
                    } label: {
                        Image(systemName: "gearshape.fill")
                            .font(.system(size: 13))
                            .foregroundStyle(.secondary)
                    }
                    .buttonStyle(.plain)
                }
                .padding(.horizontal, 24)
                .padding(.top, 16)
                .padding(.bottom, 24)

                Spacer()

                // Center Phone Standby Information
                if let device = activeDevice {
                    VStack(spacing: 20) {
                        // Phone Icon with Subtle Glow
                        ZStack {
                            Circle()
                                .fill(RadialGradient(
                                    colors: [Color.accentColor.opacity(0.25), Color.clear],
                                    center: .center,
                                    startRadius: 10,
                                    endRadius: 70
                                ))
                                .frame(width: 140, height: 140)

                            Image(systemName: "iphone.gen3")
                                .font(.system(size: 64, weight: .light))
                                .foregroundStyle(.primary)
                        }

                        // Device selector or Name
                        VStack(spacing: 6) {
                            if store.devices.count > 1 {
                                Menu {
                                    ForEach(store.devices) { d in
                                        Button(d.displayName) {
                                            store.selectedDeviceId = d.id
                                        }
                                    }
                                } label: {
                                    HStack(spacing: 4) {
                                        Text(device.displayName)
                                            .font(.system(size: 20, weight: .semibold))
                                        Image(systemName: "chevron.up.chevron.down")
                                            .font(.system(size: 11))
                                            .foregroundStyle(.secondary)
                                    }
                                }
                                .buttonStyle(.plain)
                            } else {
                                Text(device.displayName)
                                    .font(.system(size: 20, weight: .semibold))
                            }

                            HStack(spacing: 6) {
                                Circle()
                                    .fill(statusColor(for: device.reachability))
                                    .frame(width: 8, height: 8)
                                Text(statusText(for: device.reachability))
                                    .font(.system(size: 12))
                                    .foregroundStyle(.secondary)
                            }
                        }

                        // Connect / Disconnect Action
                        if store.activeSession?.isRunning == true {
                            Button(role: .destructive) {
                                store.disconnect()
                            } label: {
                                HStack(spacing: 8) {
                                    Image(systemName: "stop.circle.fill")
                                    Text("Disconnect Mirroring")
                                }
                                .font(.system(size: 14, weight: .medium))
                                .frame(maxWidth: 220)
                                .padding(.vertical, 10)
                            }
                            .buttonStyle(.borderedProminent)
                            .tint(.red)
                        } else {
                            Button {
                                Task {
                                    vm.isConnecting = true
                                    _ = await store.connect(device: device)
                                    vm.isConnecting = false
                                }
                            } label: {
                                HStack(spacing: 8) {
                                    if vm.isConnecting {
                                        ProgressView()
                                            .controlSize(.small)
                                    } else {
                                        Image(systemName: "play.fill")
                                    }
                                    Text(vm.isConnecting ? "Connecting…" : "Connect to Phone")
                                }
                                .font(.system(size: 14, weight: .semibold))
                                .frame(maxWidth: 220)
                                .padding(.vertical, 10)
                            }
                            .buttonStyle(.borderedProminent)
                            .disabled(vm.isConnecting)
                        }

                        // Options Card
                        VStack(spacing: 10) {
                            Toggle("Turn phone screen off", isOn: $vm.turnScreenOff)
                                .font(.system(size: 12))

                            HStack {
                                Text("Profile")
                                    .font(.system(size: 12))
                                    .foregroundStyle(.secondary)
                                Spacer()
                                Picker("", selection: $vm.streamingProfile) {
                                    Text("Low Latency (Fast)").tag("low_latency")
                                    Text("Native Resolution").tag("native")
                                }
                                .pickerStyle(.segmented)
                                .frame(width: 170)
                            }
                        }
                        .padding(14)
                        .background(Color(nsColor: .controlBackgroundColor).opacity(0.6))
                        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
                        .padding(.horizontal, 32)
                    }
                } else {
                    // No devices paired
                    VStack(spacing: 16) {
                        Image(systemName: "iphone.badge.plus")
                            .font(.system(size: 56, weight: .light))
                            .foregroundStyle(.secondary)

                        Text("No Phone Paired")
                            .font(.system(size: 18, weight: .semibold))

                        Text("Pair your Android phone to start secure routerless mirroring.")
                            .font(.system(size: 12))
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.center)
                            .padding(.horizontal, 32)

                        Button {
                            (NSApp.delegate as? AppDelegate)?.openPairingWindow()
                        } label: {
                            Text("Pair New Phone…")
                                .font(.system(size: 13, weight: .medium))
                                .padding(.horizontal, 16)
                                .padding(.vertical, 8)
                        }
                        .buttonStyle(.borderedProminent)
                    }
                }

                Spacer()

                // Bottom Home Indicator Gesture Pill
                Capsule()
                    .fill(Color.primary.opacity(0.35))
                    .frame(width: 140, height: 5)
                    .padding(.bottom, 10)
            }
            .frame(width: 370, height: 740)
            .background(Color(nsColor: .windowBackgroundColor))
            .clipShape(RoundedRectangle(cornerRadius: 44, style: .continuous))
            .overlay(
                RoundedRectangle(cornerRadius: 44, style: .continuous)
                    .stroke(Color(white: 0.25).opacity(0.8), lineWidth: 1.5)
            )
            .shadow(color: .black.opacity(0.3), radius: 24, x: 0, y: 12)
            .padding(20)
        }
    }

    private func statusColor(for reachability: Device.Reachability) -> Color {
        switch reachability {
        case .reachable: return .green
        case .unreachable: return .orange
        case .unknown: return .gray
        }
    }

    private func statusText(for reachability: Device.Reachability) -> String {
        switch reachability {
        case .reachable: return "Ready to mirror (Wi-Fi / TLS 1.3)"
        case .unreachable: return "Device unreachable"
        case .unknown: return "Checking reachability…"
        }
    }
}

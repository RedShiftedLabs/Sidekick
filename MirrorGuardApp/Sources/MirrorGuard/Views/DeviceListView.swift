import SwiftUI

/// Sidebar device list with pull-to-refresh and pair button.
struct DeviceListView: View {
    @Environment(DeviceStore.self) private var store
    @Binding var selection: Device.ID?

    var body: some View {
        @Bindable var store = store
        List(store.devices, selection: $selection) { device in
            DeviceRowView(device: device)
                .tag(device.id)
        }
        .navigationTitle("MirrorGuard")
        .toolbar {
            ToolbarItemGroup(placement: .primaryAction) {
                Button {
                    refresh()
                } label: {
                    Label("Refresh", systemImage: "arrow.clockwise")
                }
                .disabled(store.isRefreshing)

                Button {
                    store.showPairing = true
                } label: {
                    Label("Pair New Device", systemImage: "plus")
                }
            }
        }
        .sheet(isPresented: $store.showPairing) {
            PairingView(onDismiss: { store.showPairing = false })
                .environment(store)
        }
        .overlay {
            if store.devices.isEmpty && !store.isRefreshing {
                ContentUnavailableView {
                    Label("No Paired Devices", systemImage: "iphone.slash")
                } description: {
                    Text("Pair a device over USB using the + button above.")
                }
            }
        }
        .task {
            await store.refresh()
        }
    }

    private func refresh() {
        store.isRefreshing = true
        Task {
            await store.refresh()
            store.isRefreshing = false
        }
    }
}

struct DeviceRowView: View {
    let device: Device

    var body: some View {
        HStack(spacing: 10) {
            Circle()
                .fill(device.reachability.color)
                .frame(width: 10, height: 10)
                .animation(.easeInOut(duration: 0.3), value: device.reachability)

            VStack(alignment: .leading, spacing: 2) {
                HStack(spacing: 4) {
                    Text(device.displayName)
                        .font(.system(.body, weight: .medium))
                        .tracking(-0.2)
                    if device.isCloudSynced {
                        Image(systemName: "icloud.fill")
                            .font(.caption2)
                            .foregroundStyle(Color.accentColor)
                    }
                }

                Text(device.reachability.label)
                    .font(.system(.caption))
                    .foregroundStyle(.secondary)
            }

            Spacer()

            if device.isConnecting {
                ProgressView()
                    .scaleEffect(0.7)
            }
        }
        .padding(.vertical, 4)
    }
}

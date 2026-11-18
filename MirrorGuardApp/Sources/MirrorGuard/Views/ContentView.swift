import SwiftUI

/// Top-level content: sidebar device list + detail panel.
struct ContentView: View {
    @Environment(DeviceStore.self) private var store

    var body: some View {
        @Bindable var store = store
        NavigationSplitView {
            DeviceListView(selection: $store.selectedDeviceId)
        } detail: {
            if let id = store.selectedDeviceId, let device = store.device(id: id) {
                DeviceDetailView(device: device)
            } else {
                VStack(spacing: 16) {
                    Image(systemName: "iphone.and.arrow.forward")
                        .font(.system(size: 48))
                        .foregroundStyle(.secondary)
                    Text("Select a device to connect")
                        .foregroundStyle(.secondary)
                }
                .frame(maxWidth: .infinity, maxHeight: .infinity)
            }
        }
        .navigationSplitViewStyle(.balanced)
    }
}

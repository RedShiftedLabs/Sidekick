import SwiftUI

@Observable
@MainActor
final class PairingViewModel {
    var adbDevices: [AdbDevice] = []
    var selectedAdb: AdbDevice?
    var pairingSession: PairingSession?
    var isScanning = false
    var scanError: String?
    var phase: PairingPhase = .pickDevice

    enum PairingPhase { case pickDevice, pairing, done }

    func scanAdb() async {
        isScanning = true
        scanError = nil
        do {
            adbDevices = try await AdbScanner.listDevices()
        } catch {
            scanError = error.localizedDescription
        }
        isScanning = false
    }

    func startPairing(_ dev: AdbDevice) {
        phase = .pairing
        Task {
            let session = await PairingService.shared.pair(serial: dev.serial)
            pairingSession = session
            await session.waitForExit()
            phase = .done
        }
    }
}

/// USB pairing flow: detect ADB devices, pick one, run scrcpy-tls-pair.sh.
struct PairingView: View {
    let onDismiss: () -> Void

    @Environment(DeviceStore.self) private var store
    var vm = PairingViewModel()

    var body: some View {
        @Bindable var vm = vm
        VStack(spacing: 0) {
            // Header
            HStack {
                VStack(alignment: .leading, spacing: 4) {
                    Text("Pair New Device")
                        .font(.system(.title2, weight: .semibold))
                        .tracking(-0.3)
                    Text("Connect your Android phone via USB, then select it below.")
                        .font(.system(.subheadline))
                        .foregroundStyle(.secondary)
                }
                Spacer()
                Button {
                    onDismiss()
                } label: {
                    Image(systemName: "xmark.circle.fill")
                        .font(.title2)
                        .foregroundStyle(.secondary)
                }
                .buttonStyle(.plain)
            }
            .padding(20)
            .background(.ultraThinMaterial)

            Divider()

            switch vm.phase {
            case .pickDevice:
                pickDeviceBody(vm: vm)
            case .pairing:
                pairingBody(vm: vm)
            case .done:
                doneBody(vm: vm)
            }
        }
        .frame(width: 540, height: 440)
        .task {
            await vm.scanAdb()
        }
    }

    // MARK: - Phase views

    @ViewBuilder private func pickDeviceBody(vm: PairingViewModel) -> some View {
        @Bindable var vm = vm
        VStack(spacing: 16) {
            if vm.isScanning {
                ProgressView("Scanning for ADB devices…")
                    .padding()
            } else if let err = vm.scanError {
                ContentUnavailableView {
                    Label("ADB Error", systemImage: "exclamationmark.triangle")
                } description: {
                    Text(err)
                } actions: {
                    Button("Retry") { Task { await vm.scanAdb() } }
                }
            } else if vm.adbDevices.isEmpty {
                ContentUnavailableView {
                    Label("No USB Devices", systemImage: "cable.connector")
                } description: {
                    Text("Connect a device via USB and enable USB Debugging in Developer Options.")
                } actions: {
                    Button("Refresh") { Task { await vm.scanAdb() } }
                }
            } else {
                List(vm.adbDevices, id: \.serial, selection: $vm.selectedAdb) { dev in
                    VStack(alignment: .leading, spacing: 2) {
                        Text(dev.model ?? dev.serial)
                            .font(.system(.body, weight: .medium))
                        Text(dev.serial)
                            .font(.system(.caption, design: .monospaced))
                            .foregroundStyle(.secondary)
                    }
                    .tag(dev)
                    .padding(.vertical, 4)
                }
                .listStyle(.inset)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .safeAreaInset(edge: .bottom) {
            HStack {
                Button("Refresh") { Task { await vm.scanAdb() } }
                    .buttonStyle(.bordered)
                Spacer()
                Button("Pair") {
                    guard let dev = vm.selectedAdb else { return }
                    vm.startPairing(dev)
                }
                .buttonStyle(.borderedProminent)
                .disabled(vm.selectedAdb == nil || vm.isScanning)
            }
            .padding(20)
            .background(.ultraThinMaterial)
        }
    }

    @ViewBuilder private func pairingBody(vm: PairingViewModel) -> some View {
        VStack(spacing: 0) {
            if let session = vm.pairingSession {
                ScrollViewReader { proxy in
                    ScrollView {
                        LazyVStack(alignment: .leading, spacing: 2) {
                            ForEach(session.logLines) { line in
                                Text(line.text)
                                    .font(.system(.caption, design: .monospaced))
                                    .foregroundStyle(line.isError ? .red : .primary)
                                    .id(line.id)
                            }
                        }
                        .padding(12)
                    }
                    .onChange(of: session.logLines.count) { _, _ in
                        if let last = session.logLines.last {
                            proxy.scrollTo(last.id, anchor: .bottom)
                        }
                    }
                }
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .safeAreaInset(edge: .bottom) {
            HStack {
                Spacer()
                if vm.pairingSession?.isRunning == true {
                    Button("Cancel") { vm.pairingSession?.cancel() }
                        .buttonStyle(.bordered)
                }
            }
            .padding(20)
            .background(.ultraThinMaterial)
        }
    }

    @ViewBuilder private func doneBody(vm: PairingViewModel) -> some View {
        VStack(spacing: 20) {
            Spacer()
            if vm.pairingSession?.exitError == nil {
                Image(systemName: "checkmark.seal.fill")
                    .font(.system(size: 56))
                    .foregroundStyle(.green)
                Text("Pairing Complete")
                    .font(.system(.title2, weight: .semibold))
                Text("The device is now paired. You can connect to it from the device list.")
                    .foregroundStyle(.secondary)
                    .multilineTextAlignment(.center)
            } else {
                Image(systemName: "xmark.seal.fill")
                    .font(.system(size: 56))
                    .foregroundStyle(.red)
                Text("Pairing Failed")
                    .font(.system(.title2, weight: .semibold))
                if let err = vm.pairingSession?.exitError {
                    Text(err)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                }
            }
            Spacer()
            HStack {
                Button("Pair Another") { vm.phase = .pickDevice; Task { await vm.scanAdb() } }
                    .buttonStyle(.bordered)
                Spacer()
                Button("Done") {
                    Task { await store.refresh() }
                    onDismiss()
                }
                .buttonStyle(.borderedProminent)
            }
            .padding(20)
            .background(.ultraThinMaterial)
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }
}

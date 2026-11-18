import SwiftUI

struct SettingsView: View {
    @Environment(DeviceStore.self) private var store
    @AppStorage("scrcpy_binary_override") private var binaryOverride = ""
    @AppStorage("extra_scrcpy_args") private var extraArgs = ""
    @AppStorage("turn_screen_off") private var turnScreenOff = true

    var body: some View {
        Form {
            Section("Devices") {
                LabeledContent("Config directory") {
                    Text(DeviceStore.configRoot.path(percentEncoded: false))
                        .font(.system(.caption, design: .monospaced))
                        .foregroundStyle(.secondary)
                }

                Button("Refresh Device List") {
                    Task { await store.refresh() }
                }
            }

            Section("Connection") {
                Toggle("Turn screen off when connecting", isOn: $turnScreenOff)

                LabeledContent("Extra scrcpy arguments") {
                    TextField("e.g. --max-fps 60", text: $extraArgs)
                        .frame(width: 240)
                }

                LabeledContent("scrcpy binary override") {
                    TextField("Leave empty to use ./run build", text: $binaryOverride)
                        .frame(width: 240)
                }
            }

            Section("About") {
                LabeledContent("Version", value: "Stage 5 — MirrorGuard")
                LabeledContent("Build", value: "scrcpy-tls mTLS 1.3 + BLE P2P")
            }
        }
        .formStyle(.grouped)
        .navigationTitle("Settings")
        .frame(width: 460, height: 380)
    }
}

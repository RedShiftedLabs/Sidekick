import SwiftUI

struct SettingsView: View {
    @Environment(DeviceStore.self) private var store
    @AppStorage("scrcpy_binary_override") private var binaryOverride = ""
    @AppStorage("extra_scrcpy_args") private var extraArgs = ""
    @AppStorage("turn_screen_off") private var turnScreenOff = true
    @AppStorage("streaming_profile") private var profile = "low_latency"
    @AppStorage("custom_max_size") private var customMaxSize = 1920
    @AppStorage("custom_audio_buffer") private var customAudioBuffer = 20
    @AppStorage("custom_bitrate") private var customBitrate = "10M"
    @AppStorage("custom_max_fps") private var customMaxFps = 60

    var body: some View {
        Form {
            Section("Performance & Latency Profile") {
                Picker("Profile", selection: $profile) {
                    Text("Ultra-Low Latency (Fastest)").tag("low_latency")
                    Text("Native Fidelity (Full Panel)").tag("native")
                    Text("Custom Tuning").tag("custom")
                }
                .pickerStyle(.segmented)

                if profile == "low_latency" {
                    Text("Optimized for real-time responsiveness. Uses 1920 max bounds (36% less bandwidth), zero-delay video presentation, and 20 ms low-latency audio buffer.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                } else if profile == "native" {
                    Text("Renders at device's unscaled native resolution (1080x2400) with zero video buffer and 25 ms audio buffer.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                } else {
                    VStack(alignment: .leading, spacing: 10) {
                        Picker("Max Resolution", selection: $customMaxSize) {
                            Text("1440 (Ultra Fast)").tag(1440)
                            Text("1920 (Balanced / Retina)").tag(1920)
                            Text("Native (No Downscale)").tag(0)
                        }

                        Picker("Target Bitrate", selection: $customBitrate) {
                            Text("8 Mbps (Fastest)").tag("8M")
                            Text("10 Mbps (Recommended)").tag("10M")
                            Text("16 Mbps (High Fidelity)").tag("16M")
                        }

                        Picker("Audio Latency Buffer", selection: $customAudioBuffer) {
                            Text("15 ms (Ultra Low)").tag(15)
                            Text("20 ms (Recommended)").tag(20)
                            Text("30 ms (Balanced)").tag(30)
                            Text("50 ms (Standard)").tag(50)
                        }

                        Picker("Max FPS", selection: $customMaxFps) {
                            Text("60 FPS (OLED Sync)").tag(60)
                            Text("120 FPS (High Speed)").tag(120)
                            Text("Auto").tag(0)
                        }
                    }
                    .padding(.vertical, 4)
                }
            }

            Section("Connection") {
                Toggle("Turn screen off when connecting", isOn: $turnScreenOff)

                LabeledContent("Extra scrcpy arguments") {
                    TextField("e.g. --always-on-top", text: $extraArgs)
                        .frame(width: 240)
                }

                LabeledContent("scrcpy binary override") {
                    TextField("Leave empty to use built-in", text: $binaryOverride)
                        .frame(width: 240)
                }
            }

            Section("Active Protocol Stack") {
                LabeledContent("Transport", value: "Multiplexed TCP over TLS 1.3")
                LabeledContent("Authentication", value: "ECDSA P-256 (SPKI SHA-256 Pinned)")
                LabeledContent("TCP Optimization", value: "TCP_NODELAY + Wi-Fi WMM DSCP")
                LabeledContent("Video Decoder", value: "Apple VideoToolbox (Hardware)")
                LabeledContent("Renderer", value: "Apple Metal (Direct Presentation)")
                LabeledContent("Audio Codec", value: "Opus 48 kHz Stereo")
            }

            Section("Google Account & Cloud Sync") {
                if let user = AccountStore.shared.currentUser {
                    LabeledContent("Signed In Account") {
                        Text("\(user.displayName) (\(user.email))")
                            .foregroundStyle(.primary)
                    }
                    LabeledContent("Sync Status") {
                        Text(CloudSyncService.shared.syncState.label)
                            .foregroundStyle(.secondary)
                    }
                    Button("Manage Account & Cloud Sync…") {
                        (NSApp.delegate as? AppDelegate)?.openAccountWindow()
                    }
                } else {
                    Text("Sign in with Google to auto-sync public keys and endpoints across devices.")
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    Button("Sign in with Google…") {
                        (NSApp.delegate as? AppDelegate)?.openAccountWindow()
                    }
                }
            }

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
        }
        .formStyle(.grouped)
        .navigationTitle("Settings")
        .frame(width: 520, height: 500)
    }
}

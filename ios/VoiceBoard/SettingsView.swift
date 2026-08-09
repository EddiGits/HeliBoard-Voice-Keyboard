// SPDX-License-Identifier: GPL-3.0-only
import AVFoundation
import SwiftUI

/// Host app UI: the keyboard itself lives in the extension; this screen only
/// configures it (API key, recording UI style) and requests mic permission,
/// mirroring HeliBoard's Settings → Advanced voice options.
struct SettingsView: View {
    @State private var apiKey = VoiceSettings.apiKey
    @State private var fullscreenPanel = VoiceSettings.useFullscreenPanel
    @State private var micStatus = AVAudioSession.sharedInstance().recordPermission

    var body: some View {
        NavigationView {
            Form {
                Section {
                    SecureField("OpenAI API key (sk-…)", text: $apiKey)
                        .textContentType(.password)
                        .autocapitalization(.none)
                        .disableAutocorrection(true)
                        .onChange(of: apiKey) { VoiceSettings.apiKey = $0 }
                } header: {
                    Text("OpenAI")
                } footer: {
                    Text("Stored in the shared App Group so the keyboard can use it. "
                         + "Audio is sent to OpenAI's transcription API only while you "
                         + "use the mic key.")
                }

                Section {
                    Toggle("Full-screen recording panel", isOn: $fullscreenPanel)
                        .onChange(of: fullscreenPanel) { VoiceSettings.useFullscreenPanel = $0 }
                } header: {
                    Text("Voice input")
                } footer: {
                    Text("Off: a compact recording bar appears over the top of the keys "
                         + "(Gboard style). On: the recording controls cover the whole keyboard.")
                }

                Section {
                    HStack {
                        Text("Microphone access")
                        Spacer()
                        Text(micStatusText)
                            .foregroundColor(micStatus == .granted ? .green : .secondary)
                    }
                    if micStatus != .granted {
                        Button("Allow microphone") {
                            requestMicPermission()
                        }
                    }
                } footer: {
                    Text("The keyboard records through this permission, so grant it "
                         + "here before using the mic key.")
                }

                Section("Set up the keyboard") {
                    VStack(alignment: .leading, spacing: 8) {
                        Text("1. Open Settings → General → Keyboard → Keyboards")
                        Text("2. Tap “Add New Keyboard…” and choose VoiceBoard")
                        Text("3. Tap VoiceBoard and enable “Allow Full Access” "
                             + "(required for transcription network requests)")
                        Text("4. In any app, hold the globe key and pick VoiceBoard")
                    }
                    .font(.callout)
                    .padding(.vertical, 4)
                    Button("Open Settings") {
                        if let url = URL(string: UIApplication.openSettingsURLString) {
                            UIApplication.shared.open(url)
                        }
                    }
                }
            }
            .navigationTitle("VoiceBoard")
        }
        .navigationViewStyle(.stack)
        .onAppear { micStatus = AVAudioSession.sharedInstance().recordPermission }
    }

    private var micStatusText: String {
        switch micStatus {
        case .granted: return "Allowed"
        case .denied: return "Denied — enable in Settings"
        default: return "Not requested"
        }
    }

    private func requestMicPermission() {
        AVAudioSession.sharedInstance().requestRecordPermission { granted in
            DispatchQueue.main.async {
                micStatus = granted ? .granted : .denied
            }
        }
    }
}

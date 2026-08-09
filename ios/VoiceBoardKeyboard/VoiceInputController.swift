// SPDX-License-Identifier: GPL-3.0-only
import AVFoundation
import Foundation

protocol VoiceInputControllerDelegate: AnyObject {
    func voiceInput(_ controller: VoiceInputController, didUpdateElapsed seconds: Int, level: Float)
    func voiceInput(_ controller: VoiceInputController, didChangePaused paused: Bool)
    func voiceInputDidBeginProcessing(_ controller: VoiceInputController)
    func voiceInput(_ controller: VoiceInputController, didFinishWith text: String)
    func voiceInput(_ controller: VoiceInputController, didFailWith message: String)
}

/// iOS port of the Android `VoiceInput` recording + transcription logic.
/// Records mono AAC (m4a) and sends it to OpenAI's transcription API as a
/// multipart upload; the model, audio quality, and endpoint are fixed and only
/// the API key (shared from the host app) is configurable.
final class VoiceInputController: NSObject {

    private static let apiURL = URL(string: "https://api.openai.com/v1/audio/transcriptions")!
    private static let model = "gpt-4o-transcribe"
    // "Medium" quality, matching the Android side: mono AAC in an m4a container
    private static let sampleRate = 22_050.0
    private static let bitRate = 192_000

    weak var delegate: VoiceInputControllerDelegate?

    private(set) var isRecording = false
    private(set) var isPaused = false
    private(set) var isProcessing = false

    private var recorder: AVAudioRecorder?
    private var audioURL: URL?
    private var tickTimer: Timer?

    var isActive: Bool { isRecording || isProcessing }

    // MARK: - Recording

    func start() throws {
        guard !isActive else { return }

        let session = AVAudioSession.sharedInstance()
        try session.setCategory(.playAndRecord, mode: .default,
                                options: [.defaultToSpeaker, .allowBluetooth])
        try session.setActive(true, options: [])

        let url = FileManager.default.temporaryDirectory
            .appendingPathComponent("voice_\(Int(Date().timeIntervalSince1970 * 1000)).m4a")
        let settings: [String: Any] = [
            AVFormatIDKey: kAudioFormatMPEG4AAC,
            AVSampleRateKey: Self.sampleRate,
            AVNumberOfChannelsKey: 1,
            AVEncoderBitRateKey: Self.bitRate,
        ]
        let recorder = try AVAudioRecorder(url: url, settings: settings)
        recorder.isMeteringEnabled = true
        guard recorder.record() else {
            throw NSError(domain: "VoiceInput", code: 1, userInfo: [
                NSLocalizedDescriptionKey: "Could not start recording",
            ])
        }
        self.recorder = recorder
        audioURL = url
        isRecording = true
        isPaused = false

        tickTimer = Timer.scheduledTimer(withTimeInterval: 0.1, repeats: true) { [weak self] _ in
            self?.tick()
        }
    }

    func togglePause() {
        guard isRecording, let recorder else { return }
        if isPaused {
            recorder.record()
            isPaused = false
        } else {
            recorder.pause()
            isPaused = true
        }
        delegate?.voiceInput(self, didChangePaused: isPaused)
    }

    /// Cancels any active recording and discards the audio; safe to call anytime.
    func cancel() {
        tickTimer?.invalidate()
        tickTimer = nil
        recorder?.stop()
        recorder = nil
        if let audioURL {
            try? FileManager.default.removeItem(at: audioURL)
        }
        audioURL = nil
        isRecording = false
        isPaused = false
        isProcessing = false
        deactivateSession()
    }

    func finish() {
        guard isRecording, let recorder, let audioURL else { return }
        tickTimer?.invalidate()
        tickTimer = nil
        recorder.stop()
        self.recorder = nil
        isRecording = false
        isPaused = false
        deactivateSession()

        isProcessing = true
        delegate?.voiceInputDidBeginProcessing(self)
        transcribe(fileURL: audioURL, apiKey: VoiceSettings.apiKey)
    }

    private func tick() {
        guard let recorder, isRecording, !isPaused else { return }
        recorder.updateMeters()
        // averagePower is in dBFS (-160...0); map -50...0 dB onto 0...1
        let db = recorder.averagePower(forChannel: 0)
        let level = max(0, min(1, (db + 50) / 50))
        delegate?.voiceInput(self, didUpdateElapsed: Int(recorder.currentTime), level: level)
    }

    private func deactivateSession() {
        try? AVAudioSession.sharedInstance()
            .setActive(false, options: [.notifyOthersOnDeactivation])
    }

    // MARK: - Transcription

    private func transcribe(fileURL: URL, apiKey: String) {
        var request = URLRequest(url: Self.apiURL)
        request.httpMethod = "POST"
        request.timeoutInterval = 120
        let boundary = "----VoiceBoard\(UUID().uuidString)"
        request.setValue("multipart/form-data; boundary=\(boundary)",
                         forHTTPHeaderField: "Content-Type")
        request.setValue("Bearer \(apiKey)", forHTTPHeaderField: "Authorization")

        var body = Data()
        body.appendString("--\(boundary)\r\n")
        body.appendString("Content-Disposition: form-data; name=\"model\"\r\n\r\n")
        body.appendString("\(Self.model)\r\n")
        body.appendString("--\(boundary)\r\n")
        body.appendString("Content-Disposition: form-data; name=\"response_format\"\r\n\r\n")
        body.appendString("json\r\n")
        body.appendString("--\(boundary)\r\n")
        body.appendString("Content-Disposition: form-data; name=\"file\"; "
            + "filename=\"\(fileURL.lastPathComponent)\"\r\n")
        body.appendString("Content-Type: audio/mp4\r\n\r\n")
        do {
            body.append(try Data(contentsOf: fileURL))
        } catch {
            completeOnMain(text: nil, error: "Could not read recording: \(error.localizedDescription)")
            return
        }
        body.appendString("\r\n--\(boundary)--\r\n")

        let task = URLSession.shared.uploadTask(with: request, from: body) { [weak self] data, response, error in
            guard let self else { return }
            if let error {
                self.completeOnMain(text: nil, error: error.localizedDescription)
                return
            }
            let status = (response as? HTTPURLResponse)?.statusCode ?? -1
            let bodyText = data.flatMap { String(data: $0, encoding: .utf8) } ?? ""
            guard status == 200 else {
                self.completeOnMain(text: nil, error: "HTTP \(status): \(bodyText)")
                return
            }
            guard let data,
                  let json = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
                  let text = json["text"] as? String, !text.isEmpty else {
                self.completeOnMain(text: nil, error: "No transcription in response")
                return
            }
            self.completeOnMain(text: text, error: nil)
        }
        task.resume()
    }

    private func completeOnMain(text: String?, error: String?) {
        DispatchQueue.main.async { [self] in
            isProcessing = false
            if let audioURL {
                try? FileManager.default.removeItem(at: audioURL)
            }
            audioURL = nil
            if let text {
                delegate?.voiceInput(self, didFinishWith: text)
            } else {
                delegate?.voiceInput(self, didFailWith: error ?? "Unknown error")
            }
        }
    }
}

private extension Data {
    mutating func appendString(_ string: String) {
        append(Data(string.utf8))
    }
}

// SPDX-License-Identifier: GPL-3.0-only
import AVFoundation
import UIKit

/// Principal class of the keyboard extension: hosts the QWERTY view, drives
/// the voice input flow, and commits text through the text document proxy.
final class KeyboardViewController: UIInputViewController {

    private var keyboardView: KeyboardView!
    private let voice = VoiceInputController()
    private var overlay: RecordingOverlayView?
    private var banner: UILabel?
    private var heightConstraint: NSLayoutConstraint?

    override func viewDidLoad() {
        super.viewDidLoad()

        keyboardView = KeyboardView(frame: .zero)
        keyboardView.delegate = self
        keyboardView.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(keyboardView)
        NSLayoutConstraint.activate([
            keyboardView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
            keyboardView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
            keyboardView.topAnchor.constraint(equalTo: view.topAnchor),
            keyboardView.bottomAnchor.constraint(equalTo: view.bottomAnchor),
        ])

        voice.delegate = self
    }

    override func viewWillAppear(_ animated: Bool) {
        super.viewWillAppear(animated)
        let height: CGFloat = UIDevice.current.userInterfaceIdiom == .pad ? 300 : 254
        if heightConstraint == nil {
            let constraint = view.heightAnchor.constraint(equalToConstant: height)
            constraint.priority = UILayoutPriority(999)
            constraint.isActive = true
            heightConstraint = constraint
        }
    }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        voice.cancel()
        removeOverlay()
    }

    // MARK: - Voice flow

    private func startVoiceInput() {
        guard !voice.isActive else { return }

        if !hasFullAccess {
            showBanner("Enable “Allow Full Access” for VoiceBoard in Settings → General → Keyboard")
            return
        }
        if VoiceSettings.apiKey.isEmpty {
            showBanner("Set your OpenAI API key in the VoiceBoard app")
            return
        }
        switch AVAudioSession.sharedInstance().recordPermission {
        case .granted:
            break
        default:
            showBanner("Open the VoiceBoard app and allow microphone access first")
            return
        }

        do {
            try voice.start()
            presentOverlay(processing: false)
        } catch {
            voice.cancel()
            showBanner("Could not start recording: \(error.localizedDescription)")
        }
    }

    private func presentOverlay(processing: Bool) {
        removeOverlay()
        let fullscreen = VoiceSettings.useFullscreenPanel
        let overlay = RecordingOverlayView(style: fullscreen ? .panel : .bar,
                                           processing: processing)
        overlay.onPause = { [weak self] in self?.voice.togglePause() }
        overlay.onCancel = { [weak self] in
            self?.voice.cancel()
            self?.removeOverlay()
        }
        overlay.onDone = { [weak self] in self?.voice.finish() }
        overlay.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(overlay)
        if fullscreen {
            NSLayoutConstraint.activate([
                overlay.leadingAnchor.constraint(equalTo: view.leadingAnchor),
                overlay.trailingAnchor.constraint(equalTo: view.trailingAnchor),
                overlay.topAnchor.constraint(equalTo: view.topAnchor),
                overlay.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            ])
        } else {
            NSLayoutConstraint.activate([
                overlay.leadingAnchor.constraint(equalTo: view.leadingAnchor),
                overlay.trailingAnchor.constraint(equalTo: view.trailingAnchor),
                overlay.topAnchor.constraint(equalTo: view.topAnchor),
                overlay.heightAnchor.constraint(equalToConstant: 66),
            ])
        }
        self.overlay = overlay
    }

    private func removeOverlay() {
        overlay?.removeFromSuperview()
        overlay = nil
    }

    // MARK: - Banner (stand-in for Android toasts)

    private func showBanner(_ message: String) {
        banner?.removeFromSuperview()
        let label = PaddedLabel()
        label.text = message
        label.numberOfLines = 0
        label.textAlignment = .center
        label.font = .systemFont(ofSize: 14)
        label.textColor = Theme.text
        label.backgroundColor = Theme.barBackground
        label.layer.cornerRadius = 10
        label.clipsToBounds = true
        label.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(label)
        NSLayoutConstraint.activate([
            label.leadingAnchor.constraint(greaterThanOrEqualTo: view.leadingAnchor, constant: 12),
            label.trailingAnchor.constraint(lessThanOrEqualTo: view.trailingAnchor, constant: -12),
            label.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            label.topAnchor.constraint(equalTo: view.topAnchor, constant: 8),
        ])
        banner = label
        DispatchQueue.main.asyncAfter(deadline: .now() + 3.5) { [weak self, weak label] in
            guard let label, label === self?.banner else { return }
            label.removeFromSuperview()
            self?.banner = nil
        }
    }
}

// MARK: - KeyboardViewDelegate

extension KeyboardViewController: KeyboardViewDelegate {
    func keyboardView(_ view: KeyboardView, didInsert text: String) {
        textDocumentProxy.insertText(text)
    }

    func keyboardViewDidDelete(_ view: KeyboardView) {
        textDocumentProxy.deleteBackward()
    }

    func keyboardViewDidTapReturn(_ view: KeyboardView) {
        textDocumentProxy.insertText("\n")
    }

    func keyboardViewDidTapMic(_ view: KeyboardView) {
        startVoiceInput()
    }

    func keyboardView(_ view: KeyboardView, didCreateGlobeButton button: UIButton) {
        button.addTarget(self,
                         action: #selector(handleInputModeList(from:with:)),
                         for: .allTouchEvents)
    }
}

// MARK: - VoiceInputControllerDelegate

extension KeyboardViewController: VoiceInputControllerDelegate {
    func voiceInput(_ controller: VoiceInputController, didUpdateElapsed seconds: Int, level: Float) {
        overlay?.update(elapsed: seconds, level: level)
    }

    func voiceInput(_ controller: VoiceInputController, didChangePaused paused: Bool) {
        overlay?.setPaused(paused)
    }

    func voiceInputDidBeginProcessing(_ controller: VoiceInputController) {
        presentOverlay(processing: true)
    }

    func voiceInput(_ controller: VoiceInputController, didFinishWith text: String) {
        removeOverlay()
        textDocumentProxy.insertText(text)
    }

    func voiceInput(_ controller: VoiceInputController, didFailWith message: String) {
        removeOverlay()
        showBanner("Transcription failed: \(message)")
    }
}

/// UILabel with content padding, for the banner.
private final class PaddedLabel: UILabel {
    private let insets = UIEdgeInsets(top: 8, left: 14, bottom: 8, right: 14)

    override func drawText(in rect: CGRect) {
        super.drawText(in: rect.inset(by: insets))
    }

    override var intrinsicContentSize: CGSize {
        let size = super.intrinsicContentSize
        return CGSize(width: size.width + insets.left + insets.right,
                      height: size.height + insets.top + insets.bottom)
    }
}

// SPDX-License-Identifier: GPL-3.0-only
import UIKit

/// Recording UI shown over the keyboard, ported from the Android VoiceInput:
/// an inline Gboard-style bar over the top of the keys (default) or an
/// optional panel covering the whole keyboard, plus a "Transcribing…" state.
final class RecordingOverlayView: UIView {

    enum Style {
        case bar
        case panel
    }

    var onPause: (() -> Void)?
    var onCancel: (() -> Void)?
    var onDone: (() -> Void)?

    private let style: Style
    private let timerLabel = UILabel()
    private let levelView = UIView()
    private var levelWidth: NSLayoutConstraint?
    private var pauseButton: UIButton?

    init(style: Style, processing: Bool) {
        self.style = style
        super.init(frame: .zero)
        if processing {
            buildProcessing()
        } else {
            switch style {
            case .bar: buildBar()
            case .panel: buildPanel()
            }
        }
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) is not supported") }

    // MARK: - Updates from the recorder

    func update(elapsed seconds: Int, level: Float) {
        timerLabel.text = String(format: "%02d:%02d", seconds / 60, seconds % 60)
        levelWidth?.constant = 24 + CGFloat(level) * 120
    }

    func setPaused(_ paused: Bool) {
        let name = paused ? "play.fill" : "pause.fill"
        pauseButton?.setImage(UIImage(systemName: name), for: .normal)
        if style == .panel {
            pauseButton?.setTitle(paused ? " Resume" : " Pause", for: .normal)
        }
    }

    // MARK: - Layouts

    private func buildBar() {
        backgroundColor = .clear

        let bar = UIView()
        bar.backgroundColor = Theme.barBackground
        bar.layer.cornerRadius = 28
        bar.translatesAutoresizingMaskIntoConstraints = false
        addSubview(bar)
        NSLayoutConstraint.activate([
            bar.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 8),
            bar.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -8),
            bar.topAnchor.constraint(equalTo: topAnchor, constant: 6),
            bar.heightAnchor.constraint(equalToConstant: 56),
        ])

        let dot = makeDot(size: 15)
        timerLabel.text = "00:00"
        timerLabel.textColor = Theme.text
        timerLabel.font = .monospacedDigitSystemFont(ofSize: 18, weight: .regular)

        let levelContainer = buildLevelMeter(height: 5)

        pauseButton = makeRoundIcon("pause.fill", background: Theme.keySpecial) { [weak self] in
            self?.onPause?()
        }
        let cancelButton = makeRoundIcon("xmark", background: Theme.keySpecial) { [weak self] in
            self?.onCancel?()
        }
        let doneButton = makeRoundIcon("checkmark", background: Theme.accent) { [weak self] in
            self?.onDone?()
        }

        let stack = UIStackView(arrangedSubviews: [
            dot, timerLabel, levelContainer, pauseButton!, cancelButton, doneButton,
        ])
        stack.axis = .horizontal
        stack.alignment = .center
        stack.spacing = 8
        stack.translatesAutoresizingMaskIntoConstraints = false
        bar.addSubview(stack)
        NSLayoutConstraint.activate([
            stack.leadingAnchor.constraint(equalTo: bar.leadingAnchor, constant: 16),
            stack.trailingAnchor.constraint(equalTo: bar.trailingAnchor, constant: -10),
            stack.centerYAnchor.constraint(equalTo: bar.centerYAnchor),
        ])
    }

    private func buildPanel() {
        backgroundColor = Theme.background

        let dot = makeDot(size: 18)
        timerLabel.text = "00:00"
        timerLabel.textColor = Theme.text
        timerLabel.font = .monospacedDigitSystemFont(ofSize: 30, weight: .regular)
        let statusRow = UIStackView(arrangedSubviews: [dot, timerLabel])
        statusRow.axis = .horizontal
        statusRow.alignment = .center
        statusRow.spacing = 10

        let levelContainer = buildLevelMeter(height: 6)

        pauseButton = makePill("Pause", icon: "pause.fill", background: Theme.keySpecial) { [weak self] in
            self?.onPause?()
        }
        let cancelButton = makePill("Cancel", icon: "xmark", background: Theme.keySpecial) { [weak self] in
            self?.onCancel?()
        }
        let doneButton = makePill("Done", icon: "checkmark", background: Theme.accent) { [weak self] in
            self?.onDone?()
        }
        let controls = UIStackView(arrangedSubviews: [pauseButton!, cancelButton, doneButton])
        controls.axis = .horizontal
        controls.spacing = 10

        let column = UIStackView(arrangedSubviews: [statusRow, levelContainer, controls])
        column.axis = .vertical
        column.alignment = .center
        column.spacing = 16
        column.translatesAutoresizingMaskIntoConstraints = false
        addSubview(column)
        NSLayoutConstraint.activate([
            column.centerXAnchor.constraint(equalTo: centerXAnchor),
            column.centerYAnchor.constraint(equalTo: centerYAnchor),
        ])
    }

    private func buildProcessing() {
        backgroundColor = style == .panel ? Theme.background : .clear

        let container: UIView
        if style == .bar {
            let bar = UIView()
            bar.backgroundColor = Theme.barBackground
            bar.layer.cornerRadius = 28
            bar.translatesAutoresizingMaskIntoConstraints = false
            addSubview(bar)
            NSLayoutConstraint.activate([
                bar.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 8),
                bar.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -8),
                bar.topAnchor.constraint(equalTo: topAnchor, constant: 6),
                bar.heightAnchor.constraint(equalToConstant: 56),
            ])
            container = bar
        } else {
            container = self
        }

        let spinner = UIActivityIndicatorView(style: .medium)
        spinner.color = Theme.text
        spinner.startAnimating()

        let status = UILabel()
        status.text = "Transcribing…"
        status.textColor = style == .panel ? Theme.textDim : Theme.text
        status.font = .systemFont(ofSize: 16)

        let stack = UIStackView(arrangedSubviews: [spinner, status])
        stack.axis = style == .panel ? .vertical : .horizontal
        stack.alignment = .center
        stack.spacing = 12
        stack.translatesAutoresizingMaskIntoConstraints = false
        container.addSubview(stack)
        if style == .bar {
            NSLayoutConstraint.activate([
                stack.leadingAnchor.constraint(equalTo: container.leadingAnchor, constant: 16),
                stack.centerYAnchor.constraint(equalTo: container.centerYAnchor),
            ])
        } else {
            NSLayoutConstraint.activate([
                stack.centerXAnchor.constraint(equalTo: container.centerXAnchor),
                stack.centerYAnchor.constraint(equalTo: container.centerYAnchor),
            ])
        }
    }

    // MARK: - Pieces

    private func makeDot(size: CGFloat) -> UIView {
        let dot = UILabel()
        dot.text = "●"
        dot.textColor = Theme.recordRed
        dot.font = .systemFont(ofSize: size)
        return dot
    }

    private func buildLevelMeter(height: CGFloat) -> UIView {
        let container = UIView()
        container.setContentHuggingPriority(.defaultLow, for: .horizontal)
        levelView.backgroundColor = Theme.accent
        levelView.layer.cornerRadius = 3
        levelView.translatesAutoresizingMaskIntoConstraints = false
        container.addSubview(levelView)
        let width = levelView.widthAnchor.constraint(equalToConstant: 24)
        levelWidth = width
        NSLayoutConstraint.activate([
            width,
            levelView.heightAnchor.constraint(equalToConstant: height),
            levelView.leadingAnchor.constraint(equalTo: container.leadingAnchor),
            levelView.centerYAnchor.constraint(equalTo: container.centerYAnchor),
            container.widthAnchor.constraint(greaterThanOrEqualToConstant: 60),
            container.heightAnchor.constraint(greaterThanOrEqualToConstant: height),
        ])
        return container
    }

    private func makeRoundIcon(_ systemName: String, background: UIColor,
                               action: @escaping () -> Void) -> UIButton {
        let button = UIButton(type: .system)
        button.backgroundColor = background
        button.layer.cornerRadius = 21
        button.tintColor = .white
        button.setImage(UIImage(systemName: systemName), for: .normal)
        button.addAction(UIAction { _ in action() }, for: .touchUpInside)
        NSLayoutConstraint.activate([
            button.widthAnchor.constraint(equalToConstant: 42),
            button.heightAnchor.constraint(equalToConstant: 42),
        ])
        return button
    }

    private func makePill(_ title: String, icon: String, background: UIColor,
                          action: @escaping () -> Void) -> UIButton {
        let button = UIButton(type: .system)
        button.backgroundColor = background
        button.layer.cornerRadius = 24
        button.tintColor = .white
        button.setTitleColor(.white, for: .normal)
        button.titleLabel?.font = .systemFont(ofSize: 15)
        button.setTitle(" \(title)", for: .normal)
        button.setImage(UIImage(systemName: icon), for: .normal)
        button.contentEdgeInsets = UIEdgeInsets(top: 0, left: 16, bottom: 0, right: 16)
        button.addAction(UIAction { _ in action() }, for: .touchUpInside)
        button.heightAnchor.constraint(equalToConstant: 48).isActive = true
        return button
    }
}

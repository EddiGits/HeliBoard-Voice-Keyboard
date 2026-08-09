// SPDX-License-Identifier: GPL-3.0-only
import UIKit

protocol KeyboardViewDelegate: AnyObject {
    func keyboardView(_ view: KeyboardView, didInsert text: String)
    func keyboardViewDidDelete(_ view: KeyboardView)
    func keyboardViewDidTapReturn(_ view: KeyboardView)
    func keyboardViewDidTapMic(_ view: KeyboardView)
    /// The globe button must be wired to UIInputViewController.handleInputModeList.
    func keyboardView(_ view: KeyboardView, didCreateGlobeButton button: UIButton)
}

/// Programmatic QWERTY keyboard (letters / symbols / extra symbols layers)
/// with shift, autorepeating delete, globe, and a mic key for voice input.
final class KeyboardView: UIView {

    private enum ShiftState {
        case off, on, capsLock
    }

    weak var delegate: KeyboardViewDelegate?

    private var layer_: KeyboardLayer = .letters
    private var shiftState: ShiftState = .off
    private var lastShiftTap: TimeInterval = 0

    private let rowsStack = UIStackView()
    private var shiftButton: UIButton?
    private var deleteTimer: Timer?

    private let keyHeightPadding: CGFloat = 10

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = Theme.background
        rowsStack.axis = .vertical
        rowsStack.distribution = .fillEqually
        rowsStack.spacing = 8
        rowsStack.translatesAutoresizingMaskIntoConstraints = false
        addSubview(rowsStack)
        NSLayoutConstraint.activate([
            rowsStack.leadingAnchor.constraint(equalTo: leadingAnchor, constant: 4),
            rowsStack.trailingAnchor.constraint(equalTo: trailingAnchor, constant: -4),
            rowsStack.topAnchor.constraint(equalTo: topAnchor, constant: 8),
            rowsStack.bottomAnchor.constraint(equalTo: safeAreaLayoutGuide.bottomAnchor, constant: -6),
        ])
        rebuild()
    }

    required init?(coder: NSCoder) { fatalError("init(coder:) is not supported") }

    // MARK: - Building

    private func rebuild() {
        rowsStack.arrangedSubviews.forEach { $0.removeFromSuperview() }
        shiftButton = nil

        for row in KeyboardLayout.rows(for: layer_) {
            let rowStack = UIStackView()
            rowStack.axis = .horizontal
            rowStack.spacing = 5
            rowStack.distribution = .fill

            var referenceButton: (button: UIButton, width: CGFloat)?
            for def in row {
                let button = makeButton(for: def)
                rowStack.addArrangedSubview(button)
                if let ref = referenceButton {
                    button.widthAnchor.constraint(
                        equalTo: ref.button.widthAnchor,
                        multiplier: def.width / ref.width
                    ).isActive = true
                } else {
                    referenceButton = (button, def.width)
                }
            }
            rowsStack.addArrangedSubview(rowStack)
        }
        updateShiftAppearance()
    }

    private func makeButton(for def: KeyDef) -> UIButton {
        let button = KeyButton(type: .system)
        button.layer.cornerRadius = 6
        button.tintColor = Theme.text
        button.setTitleColor(Theme.text, for: .normal)

        switch def.type {
        case .character(let s):
            button.backgroundColor = Theme.key
            button.titleLabel?.font = .systemFont(ofSize: 22)
            button.setTitle(displayedCharacter(s), for: .normal)
            button.addTarget(self, action: #selector(characterTapped(_:)), for: .touchUpInside)
        case .shift:
            button.backgroundColor = Theme.keySpecial
            button.setImage(shiftImage(), for: .normal)
            button.addTarget(self, action: #selector(shiftTapped(_:)), for: .touchUpInside)
            shiftButton = button
        case .delete:
            button.backgroundColor = Theme.keySpecial
            button.setImage(UIImage(systemName: "delete.left"), for: .normal)
            button.addTarget(self, action: #selector(deleteTouchDown), for: .touchDown)
            button.addTarget(self, action: #selector(deleteTouchUp),
                             for: [.touchUpInside, .touchUpOutside, .touchCancel, .touchDragExit])
        case .space:
            button.backgroundColor = Theme.key
            button.titleLabel?.font = .systemFont(ofSize: 15)
            button.setTitle("space", for: .normal)
            button.setTitleColor(Theme.textDim, for: .normal)
            button.addTarget(self, action: #selector(spaceTapped), for: .touchUpInside)
        case .ret:
            button.backgroundColor = Theme.accent
            button.setImage(UIImage(systemName: "return"), for: .normal)
            button.tintColor = .white
            button.addTarget(self, action: #selector(returnTapped), for: .touchUpInside)
        case .globe:
            button.backgroundColor = Theme.keySpecial
            button.setImage(UIImage(systemName: "globe"), for: .normal)
            delegate?.keyboardView(self, didCreateGlobeButton: button)
        case .mic:
            button.backgroundColor = Theme.keySpecial
            button.setImage(UIImage(systemName: "mic.fill"), for: .normal)
            button.tintColor = Theme.accent
            button.addTarget(self, action: #selector(micTapped), for: .touchUpInside)
        case .switchLayer(let target):
            button.backgroundColor = Theme.keySpecial
            button.titleLabel?.font = .systemFont(ofSize: 16)
            button.setTitle(KeyboardLayout.label(for: def.type), for: .normal)
            button.addTarget(self, action: #selector(layerTapped(_:)), for: .touchUpInside)
            button.layerTarget = target
        }
        return button
    }

    private func displayedCharacter(_ s: String) -> String {
        guard layer_ == .letters else { return s }
        return shiftState == .off ? s : s.uppercased()
    }

    private func shiftImage() -> UIImage? {
        switch shiftState {
        case .off: return UIImage(systemName: "shift")
        case .on: return UIImage(systemName: "shift.fill")
        case .capsLock: return UIImage(systemName: "capslock.fill")
        }
    }

    private func updateShiftAppearance() {
        shiftButton?.setImage(shiftImage(), for: .normal)
        shiftButton?.tintColor = shiftState == .off ? Theme.text : Theme.accent
        // refresh letter labels for the current case
        for case let rowStack as UIStackView in rowsStack.arrangedSubviews {
            for case let key as KeyButton in rowStack.arrangedSubviews {
                if let title = key.title(for: .normal), title.count == 1, layer_ == .letters,
                   title.rangeOfCharacter(from: .letters) != nil {
                    key.setTitle(shiftState == .off ? title.lowercased() : title.uppercased(),
                                 for: .normal)
                }
            }
        }
    }

    // MARK: - Key actions

    @objc private func characterTapped(_ sender: UIButton) {
        guard var text = sender.title(for: .normal) else { return }
        if layer_ == .letters {
            text = shiftState == .off ? text.lowercased() : text.uppercased()
        }
        delegate?.keyboardView(self, didInsert: text)
        if shiftState == .on {
            shiftState = .off
            updateShiftAppearance()
        }
    }

    @objc private func shiftTapped(_ sender: UIButton) {
        let now = Date().timeIntervalSince1970
        if now - lastShiftTap < 0.3 {
            shiftState = .capsLock
        } else {
            shiftState = shiftState == .off ? .on : .off
        }
        lastShiftTap = now
        updateShiftAppearance()
    }

    @objc private func deleteTouchDown() {
        delegate?.keyboardViewDidDelete(self)
        deleteTimer?.invalidate()
        deleteTimer = Timer.scheduledTimer(withTimeInterval: 0.5, repeats: false) { [weak self] _ in
            guard let self else { return }
            self.deleteTimer = Timer.scheduledTimer(withTimeInterval: 0.08, repeats: true) { [weak self] _ in
                guard let self else { return }
                self.delegate?.keyboardViewDidDelete(self)
            }
        }
    }

    @objc private func deleteTouchUp() {
        deleteTimer?.invalidate()
        deleteTimer = nil
    }

    @objc private func spaceTapped() {
        delegate?.keyboardView(self, didInsert: " ")
    }

    @objc private func returnTapped() {
        delegate?.keyboardViewDidTapReturn(self)
    }

    @objc private func micTapped() {
        delegate?.keyboardViewDidTapMic(self)
    }

    @objc private func layerTapped(_ sender: UIButton) {
        guard let key = sender as? KeyButton, let target = key.layerTarget else { return }
        layer_ = target
        shiftState = .off
        rebuild()
    }
}

/// UIButton subclass carrying the layer-switch target for switch keys.
final class KeyButton: UIButton {
    var layerTarget: KeyboardLayer?
}

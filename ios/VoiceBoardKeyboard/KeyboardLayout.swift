// SPDX-License-Identifier: GPL-3.0-only
import Foundation
import CoreGraphics

enum KeyboardLayer {
    case letters
    case symbols
    case extraSymbols
}

enum KeyType: Equatable {
    /// Inserts its string; letters are case-adjusted by the shift state.
    case character(String)
    case shift
    case delete
    case space
    case ret
    case globe
    case mic
    case switchLayer(KeyboardLayer)
}

struct KeyDef {
    let type: KeyType
    /// Width relative to a plain character key (1.0 = one tenth of the row).
    var width: CGFloat = 1.0

    static func chars(_ s: String) -> [KeyDef] {
        s.map { KeyDef(type: .character(String($0))) }
    }
}

enum KeyboardLayout {
    static func rows(for layer: KeyboardLayer) -> [[KeyDef]] {
        switch layer {
        case .letters:
            return [
                KeyDef.chars("qwertyuiop"),
                KeyDef.chars("asdfghjkl"),
                [KeyDef(type: .shift, width: 1.5)]
                    + KeyDef.chars("zxcvbnm")
                    + [KeyDef(type: .delete, width: 1.5)],
                bottomRow(switchTo: .symbols),
            ]
        case .symbols:
            return [
                KeyDef.chars("1234567890"),
                KeyDef.chars("-/:;()$&@\""),
                [KeyDef(type: .switchLayer(.extraSymbols), width: 1.5)]
                    + KeyDef.chars(".,?!'’…")
                    + [KeyDef(type: .delete, width: 1.5)],
                bottomRow(switchTo: .letters),
            ]
        case .extraSymbols:
            return [
                KeyDef.chars("[]{}#%^*+="),
                KeyDef.chars("_\\|~<>€£¥•"),
                [KeyDef(type: .switchLayer(.symbols), width: 1.5)]
                    + KeyDef.chars(".,?!'’…")
                    + [KeyDef(type: .delete, width: 1.5)],
                bottomRow(switchTo: .letters),
            ]
        }
    }

    private static func bottomRow(switchTo layer: KeyboardLayer) -> [KeyDef] {
        [
            KeyDef(type: .switchLayer(layer), width: 1.5),
            KeyDef(type: .globe, width: 1.0),
            KeyDef(type: .mic, width: 1.0),
            KeyDef(type: .space, width: 4.0),
            KeyDef(type: .ret, width: 2.5),
        ]
    }

    static func label(for type: KeyType) -> String? {
        switch type {
        case .character(let s): return s
        case .space: return "space"
        case .ret: return "return"
        case .switchLayer(.letters): return "ABC"
        case .switchLayer(.symbols): return "123"
        case .switchLayer(.extraSymbols): return "#+="
        default: return nil // uses an SF Symbol icon instead
        }
    }
}

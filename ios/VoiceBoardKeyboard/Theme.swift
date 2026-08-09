// SPDX-License-Identifier: GPL-3.0-only
import UIKit

/// Dark palette matching the Android VoiceInput UI.
enum Theme {
    static let background = UIColor(hex: 0x1F1F24)     // PANEL_BG
    static let barBackground = UIColor(hex: 0x232328)  // BAR_BG
    static let key = UIColor(hex: 0x50505A)
    static let keySpecial = UIColor(hex: 0x3B3B42)     // KEY_SPECIAL
    static let text = UIColor(hex: 0xE9E9EC)           // TEXT
    static let textDim = UIColor(hex: 0xA8A8B0)        // TEXT_DIM
    static let accent = UIColor(hex: 0x4C8DF6)         // ACCENT
    static let recordRed = UIColor(hex: 0xF04438)      // RECORD_RED
}

extension UIColor {
    convenience init(hex: UInt32) {
        self.init(
            red: CGFloat((hex >> 16) & 0xFF) / 255.0,
            green: CGFloat((hex >> 8) & 0xFF) / 255.0,
            blue: CGFloat(hex & 0xFF) / 255.0,
            alpha: 1.0
        )
    }
}

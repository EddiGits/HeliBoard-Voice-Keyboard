// SPDX-License-Identifier: GPL-3.0-only
import Foundation

/// Settings shared between the VoiceBoard host app and the keyboard extension
/// through an App Group, mirroring the Android app's SharedPreferences keys.
///
/// If you change the App Group id in project.yml, change `appGroupID` here too.
enum VoiceSettings {
    static let appGroupID = "group.com.eddigits.voiceboard"

    static let apiKeyKey = "openai_api_key"
    static let fullscreenPanelKey = "voice_fullscreen_panel"

    static var defaults: UserDefaults {
        UserDefaults(suiteName: appGroupID) ?? .standard
    }

    static var apiKey: String {
        get { defaults.string(forKey: apiKeyKey) ?? "" }
        set { defaults.set(newValue, forKey: apiKeyKey) }
    }

    static var useFullscreenPanel: Bool {
        get { defaults.bool(forKey: fullscreenPanelKey) }
        set { defaults.set(newValue, forKey: fullscreenPanelKey) }
    }
}

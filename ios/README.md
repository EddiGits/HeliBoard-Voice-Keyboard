# VoiceBoard — iOS / iPadOS voice keyboard

An iPhone and iPad port of this repo's voice keyboard: a custom keyboard
extension with a QWERTY layout and a mic key that records audio, transcribes it
with OpenAI's transcription API, and inserts the text — the same flow as the
Android `VoiceInput` (inline Gboard-style recording bar by default, optional
full-screen panel, pause/resume, cancel, live level meter and timer).

Two targets, all Swift, no third-party dependencies:

| Target | What it is |
| --- | --- |
| **VoiceBoard** (app) | Host app with settings: OpenAI API key, recording-UI style, mic permission, setup instructions |
| **VoiceBoardKeyboard** (extension) | The actual keyboard (`com.apple.keyboard-service` extension) |

Settings are shared between the two through an App Group
(`group.com.eddigits.voiceboard`), the iOS equivalent of the Android app's
SharedPreferences (same keys: `openai_api_key`, `voice_fullscreen_panel`).

## Building

Requirements: a Mac with Xcode 15+, an Apple Developer account (free is fine
for on-device testing), and [XcodeGen](https://github.com/yonaskolb/XcodeGen)
(`brew install xcodegen`). The `.xcodeproj` is generated, not committed.

```sh
cd ios
xcodegen generate
open VoiceBoard.xcodeproj
```

Then in Xcode:

1. Select your **Team** under *Signing & Capabilities* for **both** targets
   (or set `DEVELOPMENT_TEAM` in `project.yml` and regenerate).
2. If Apple's portal rejects the bundle ids or App Group as taken, change
   `bundleIdPrefix` in `project.yml` **and** the App Group id in both
   `project.yml` and `Shared/VoiceSettings.swift`, then regenerate.
3. Build & run the **VoiceBoard** scheme on a real device (keyboard
   extensions and the microphone behave poorly in the simulator).

## Using it

1. Open the VoiceBoard app: paste your OpenAI API key and allow the microphone.
2. Settings → General → Keyboard → Keyboards → *Add New Keyboard…* →
   **VoiceBoard**, then tap it and enable **Allow Full Access** (required — a
   keyboard extension gets network access and the shared API key only with
   full access).
3. In any app, hold the globe key, pick VoiceBoard, and tap the mic key:
   record → ✓ → the transcription is typed into the text field.

## Notes & known limitations

- The transcription model is fixed to `gpt-4o-transcribe` (the Android code's
  `gpt-transcribe` is not a valid OpenAI model id); audio is mono AAC/m4a at
  22.05 kHz like the Android "medium" quality setting.
- Apple restricts what keyboard extensions may do, and on some iOS versions
  activating a recording audio session from inside a keyboard extension can be
  refused by the system. If that happens the keyboard shows an error banner
  instead of recording; the fallback is to keep the API key set and use the
  system dictation, or record in the host app. Gboard/SwiftKey-style in-keyboard
  dictation works on current iOS releases with Full Access enabled.
- Typing features are intentionally minimal (letters/symbols layers, shift with
  double-tap caps lock, autorepeating delete). This is a voice-first port, not
  a port of HeliBoard's full typing engine, suggestions, or themes.
- Privacy matches the Android side: nothing leaves the device except the audio
  clip sent directly to `api.openai.com` when you finish a recording; clips are
  deleted after transcription.

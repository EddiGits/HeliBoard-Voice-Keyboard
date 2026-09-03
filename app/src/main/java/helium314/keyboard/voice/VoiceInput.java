// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.voice;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.PopupWindow;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import helium314.keyboard.event.Event;
import helium314.keyboard.keyboard.KeyboardSwitcher;
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode;
import helium314.keyboard.latin.LatinIME;
import helium314.keyboard.latin.common.Constants;
import helium314.keyboard.latin.permissions.PermissionsUtil;
import helium314.keyboard.latin.utils.DeviceProtectedUtils;

/**
 * Built-in voice input. The mic key records audio, transcribes it with
 * OpenAI's transcription API, and commits the result as text.
 *
 * UI modes: an inline recording bar over the toolbar (default), an optional
 * full-screen panel over the keys, and a persistent voice-only mode that
 * replaces the keys with a voice panel until switched back.
 *
 * Also keeps a transcription history (searchable, pruned after 30 days, audio
 * kept for the latest 10) and preserves interrupted or failed recordings as
 * "unsent" so they can be played back and transcribed later.
 */
public class VoiceInput {
    public static final String PREF_API_KEY = "openai_api_key";
    public static final String PREF_FULLSCREEN_PANEL = "voice_fullscreen_panel";
    public static final String PREF_VOICE_MODE = "voice_only_mode";
    private static final String PREF_HISTORY = "voice_history";
    private static final String PREF_UNSENT = "voice_unsent_recording";

    private static final String API_URL = "https://api.openai.com/v1/audio/transcriptions";
    private static final String MODEL = "gpt-transcribe";
    // "Medium" quality: mono AAC in an m4a container
    private static final int SAMPLE_RATE = 22050;
    private static final int BIT_RATE = 192000;

    private static final String AUDIO_DIR = "voice_audio";
    private static final int HISTORY_MAX_ENTRIES = 200;
    private static final long HISTORY_MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000;
    private static final int AUDIO_KEEP = 10;
    // recordings shorter than this are discarded when the keyboard closes;
    // longer ones are kept as "unsent" so a long dictation is never lost
    private static final long KEEP_ON_HIDE_MS = 15000;
    private static final String ENTRY_SEP = "\u0002";
    private static final String FIELD_SEP = "\u0001";

    private static final String BAR_BG = "#232328";
    private static final String PANEL_BG = "#1F1F24";
    private static final String CARD_BG = "#2E2E34";
    private static final String TEXT = "#E9E9EC";
    private static final String TEXT_DIM = "#A8A8B0";
    private static final String KEY_SPECIAL = "#3B3B42";
    private static final String ACCENT = "#4C8DF6";
    private static final String RECORD_RED = "#F04438";

    private static final int STATE_IDLE = 0;
    private static final int STATE_RECORDING = 1;
    private static final int STATE_PROCESSING = 2;

    private final LatinIME mLatinIme;
    private final Handler mHandler = new Handler(Looper.getMainLooper());

    private MediaRecorder mRecorder;
    private File mAudioFile;
    private PopupWindow mPopup;
    private PopupWindow mSearchPopup;
    private TextView mTimerText;
    private View mLevelBar;
    private Button mPauseBtn;
    private boolean mRecording = false;
    private boolean mPaused = false;
    private boolean mProcessing = false;
    private long mStartTime = 0;
    private long mPausedElapsedMs = 0;

    private MediaPlayer mPlayer;
    private Button mPlayingBtn;

    private boolean mSearchActive = false;
    private final StringBuilder mQuery = new StringBuilder();

    private static class Entry {
        long epoch;
        String text;
        String audio; // file name in AUDIO_DIR, or empty
    }

    private final Runnable mTimerTick = new Runnable() {
        @Override
        public void run() {
            if (!mRecording || mPaused || mTimerText == null) return;
            final long seconds =
                    (mPausedElapsedMs + System.currentTimeMillis() - mStartTime) / 1000;
            mTimerText.setText(formatTime(seconds));
            mHandler.postDelayed(this, 1000);
        }
    };

    private final Runnable mLevelTick = new Runnable() {
        @Override
        public void run() {
            if (!mRecording || mPaused || mLevelBar == null || mRecorder == null) return;
            int amplitude = 0;
            try {
                amplitude = mRecorder.getMaxAmplitude();
            } catch (Exception ignored) {}
            final float normalized = Math.min(1.0f, amplitude / 32767f);
            final int width = dp(24) + (int) (normalized * dp(120));
            final ViewGroup.LayoutParams params = mLevelBar.getLayoutParams();
            params.width = width;
            mLevelBar.setLayoutParams(params);
            mHandler.postDelayed(this, 100);
        }
    };

    public VoiceInput(final LatinIME latinIme) {
        mLatinIme = latinIme;
    }

    // ---------- Entry points ----------

    /** Mic key tap. */
    public void onVoiceKey() {
        try {
            if (mSearchActive) exitSearch();
            onVoiceKeyInner();
        } catch (Exception e) {
            android.util.Log.e("VoiceInput", "voice key failed", e);
            toast("Voice input error: " + e.getMessage());
        }
    }

    private void onVoiceKeyInner() {
        if (mRecording || mProcessing) return;
        if (!checkReady()) return;
        startRecording();
    }

    private boolean checkReady() {
        final SharedPreferences prefs = prefs();
        final String apiKey = prefs.getString(PREF_API_KEY, "");
        if (apiKey == null || apiKey.isEmpty()) {
            toast("Set your OpenAI API key in HeliBoard Settings → Advanced");
            return false;
        }
        if (!PermissionsUtil.checkAllPermissionsGranted(mLatinIme, Manifest.permission.RECORD_AUDIO)) {
            toast("Allow microphone for HeliBoard in system settings");
            final Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", mLatinIme.getPackageName(), null));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            try {
                mLatinIme.startActivity(intent);
            } catch (Exception ignored) {}
            return false;
        }
        return true;
    }

    /** Keyboard became visible: in voice-only mode show the panel and start recording. */
    public void onWindowShown() {
        if (mSearchActive) exitSearch();
        if (!isVoiceMode()) return;
        whenKeyboardReady(new Runnable() {
            @Override
            public void run() {
                if (!isVoiceMode() || !mLatinIme.isInputViewShown()) return;
                if (mRecording || mProcessing) {
                    if (mPopup == null) renderUi();
                    return;
                }
                if (hasKeyAndPermission()) startRecording();
                else renderUi();
            }
        }, 0);
    }

    // the keyboard view may not be attached/measured yet right after show
    private void whenKeyboardReady(final Runnable action, final int attempt) {
        final View anchor = KeyboardSwitcher.getInstance().getMainKeyboardView();
        if (anchor != null && anchor.getWindowToken() != null && anchor.getWidth() > 0) {
            action.run();
            return;
        }
        if (attempt < 12) {
            mHandler.postDelayed(new Runnable() {
                @Override
                public void run() { whenKeyboardReady(action, attempt + 1); }
            }, 50);
        }
    }

    private boolean hasKeyAndPermission() {
        final String apiKey = prefs().getString(PREF_API_KEY, "");
        return apiKey != null && !apiKey.isEmpty()
                && PermissionsUtil.checkAllPermissionsGranted(mLatinIme, Manifest.permission.RECORD_AUDIO);
    }

    /** Toolbar key: switch between voice-only mode and the normal keyboard. */
    public void toggleVoiceMode() {
        if (mRecording) {
            toast("Finish or cancel the recording first");
            return;
        }
        if (mSearchActive) exitSearch();
        stopPlayback();
        final boolean enable = !isVoiceMode();
        setVoiceMode(enable);
        if (enable) onWindowShown(); else dismissPopup();
    }

    /**
     * Keyboard hidden. Short recordings (typically auto-started) are discarded;
     * long ones are kept as "unsent" so they can be transcribed later.
     */
    public void onWindowHidden() {
        if (mSearchActive) exitSearch();
        stopPlayback();
        if (mRecording) {
            final long elapsed = mPausedElapsedMs
                    + (mPaused ? 0 : System.currentTimeMillis() - mStartTime);
            if (elapsed >= KEEP_ON_HIDE_MS) interruptRecording();
            else discardRecording();
        } else if (!mProcessing) {
            dismissPopup();
        }
        keepScreenOn(false);
    }

    private void discardRecording() {
        mHandler.removeCallbacks(mTimerTick);
        mHandler.removeCallbacks(mLevelTick);
        releaseRecorder();
        mRecording = false;
        mPaused = false;
        if (mAudioFile != null) {
            mAudioFile.delete();
            mAudioFile = null;
        }
        dismissPopup();
    }

    // ---------- Voice-mode key row (backspace, space, period, enter) ----------

    private void sendKey(final int code) {
        mLatinIme.onCodeInput(code, Constants.NOT_A_COORDINATE, Constants.NOT_A_COORDINATE, false);
    }

    private View makeKeyRow() {
        final LinearLayout row = new LinearLayout(mLatinIme);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        final LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        rowParams.setMargins(0, dp(6), 0, 0);
        row.setLayoutParams(rowParams);

        final Button backspace = makePillButton("⌫", KEY_SPECIAL, null, 46);
        final Runnable repeat = new Runnable() {
            @Override
            public void run() {
                sendKey(KeyCode.DELETE);
                mHandler.postDelayed(this, 50);
            }
        };
        backspace.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent event) {
                switch (event.getAction()) {
                    case MotionEvent.ACTION_DOWN:
                        v.setPressed(true);
                        sendKey(KeyCode.DELETE);
                        mHandler.postDelayed(repeat, 400);
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        v.setPressed(false);
                        mHandler.removeCallbacks(repeat);
                        return true;
                }
                return false;
            }
        });
        row.addView(weighted(backspace, 1.3f));

        row.addView(weighted(makePillButton("Space", KEY_SPECIAL, new View.OnClickListener() {
            @Override
            public void onClick(View v) { sendKey(Constants.CODE_SPACE); }
        }, 46), 3.2f));
        row.addView(weighted(makePillButton(".", KEY_SPECIAL, new View.OnClickListener() {
            @Override
            public void onClick(View v) { sendKey('.'); }
        }, 46), 1f));
        row.addView(weighted(makePillButton("↵", ACCENT, new View.OnClickListener() {
            @Override
            public void onClick(View v) { sendKey(Constants.CODE_ENTER); }
        }, 46), 1.4f));
        return row;
    }

    private View weighted(final View v, final float weight) {
        final LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, dp(46));
        p.weight = weight;
        p.setMargins(dp(3), 0, dp(3), 0);
        v.setLayoutParams(p);
        return v;
    }

    /** Cancels an active recording and hides the UI. */
    public void cancel() {
        mHandler.removeCallbacks(mTimerTick);
        mHandler.removeCallbacks(mLevelTick);
        releaseRecorder();
        mRecording = false;
        mPaused = false;
        mProcessing = false;
        if (mAudioFile != null) {
            mAudioFile.delete();
            mAudioFile = null;
        }
        keepScreenOn(false);
        if (isVoiceMode()) renderUi(); else dismissPopup();
    }

    public boolean isVoiceMode() {
        return prefs().getBoolean(PREF_VOICE_MODE, false);
    }

    private void setVoiceMode(final boolean enabled) {
        prefs().edit().putBoolean(PREF_VOICE_MODE, enabled).apply();
    }

    private boolean useFullScreenPanel() {
        return prefs().getBoolean(PREF_FULLSCREEN_PANEL, false);
    }

    private SharedPreferences prefs() {
        return DeviceProtectedUtils.getSharedPreferences(mLatinIme);
    }

    // ---------- Recording ----------

    private void startRecording() {
        try {
            mAudioFile = new File(mLatinIme.getCacheDir(),
                    "voice_" + System.currentTimeMillis() + ".m4a");
            mRecorder = new MediaRecorder();
            mRecorder.setAudioSource(MediaRecorder.AudioSource.MIC);
            mRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            mRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            mRecorder.setAudioEncodingBitRate(BIT_RATE);
            mRecorder.setAudioSamplingRate(SAMPLE_RATE);
            mRecorder.setAudioChannels(1);
            mRecorder.setOutputFile(mAudioFile.getAbsolutePath());
            mRecorder.prepare();
            mRecorder.start();
        } catch (Exception e) {
            releaseRecorder();
            toast("Could not start recording: " + e.getMessage());
            return;
        }
        mRecording = true;
        mPaused = false;
        mPausedElapsedMs = 0;
        mStartTime = System.currentTimeMillis();
        keepScreenOn(true);
        renderUi();
        mHandler.post(mTimerTick);
        mHandler.post(mLevelTick);
    }

    private void togglePause() {
        if (!mRecording || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return;
        try {
            if (mPaused) {
                mRecorder.resume();
                mPaused = false;
                mStartTime = System.currentTimeMillis();
                mHandler.post(mTimerTick);
                mHandler.post(mLevelTick);
            } else {
                mRecorder.pause();
                mPaused = true;
                mPausedElapsedMs += System.currentTimeMillis() - mStartTime;
                mHandler.removeCallbacks(mTimerTick);
                mHandler.removeCallbacks(mLevelTick);
            }
            if (mPauseBtn != null) mPauseBtn.setText(pauseLabel());
        } catch (Exception e) {
            toast("Pause failed: " + e.getMessage());
        }
    }

    private String pauseLabel() {
        if (isVoiceMode() || useFullScreenPanel()) return mPaused ? "▶ Resume" : "⏸ Pause";
        return mPaused ? "▶" : "⏸";
    }

    /** Done: stop, park the audio as "unsent", then transcribe it. */
    private void finishRecording() {
        if (!mRecording) return;
        mHandler.removeCallbacks(mTimerTick);
        mHandler.removeCallbacks(mLevelTick);
        mRecording = false;
        mPaused = false;
        boolean stopped = false;
        try {
            mRecorder.stop();
            stopped = true;
        } catch (Exception ignored) {}
        releaseRecorder();
        keepScreenOn(false);
        if (!stopped || mAudioFile == null || mAudioFile.length() < 1000) {
            if (mAudioFile != null) mAudioFile.delete();
            mAudioFile = null;
            toast("Recording too short");
            if (isVoiceMode()) renderUi(); else dismissPopup();
            return;
        }
        final File unsent = parkAsUnsent(mAudioFile);
        mAudioFile = null;
        if (unsent == null) {
            toast("Could not save recording");
            if (isVoiceMode()) renderUi(); else dismissPopup();
            return;
        }
        mProcessing = true;
        renderUi();
        transcribe(unsent);
    }

    /** Keyboard hidden mid-recording: finalize and keep the audio for later. */
    private void interruptRecording() {
        mHandler.removeCallbacks(mTimerTick);
        mHandler.removeCallbacks(mLevelTick);
        mRecording = false;
        mPaused = false;
        boolean stopped = false;
        try {
            mRecorder.stop();
            stopped = true;
        } catch (Exception ignored) {}
        releaseRecorder();
        dismissPopup();
        if (stopped && mAudioFile != null && mAudioFile.length() >= 1000) {
            if (parkAsUnsent(mAudioFile) != null) {
                toast("Recording saved. Long-press the mic to retrieve it.");
            }
        } else if (mAudioFile != null) {
            mAudioFile.delete();
        }
        mAudioFile = null;
    }

    /** Moves a finished recording into permanent storage and remembers it as unsent. */
    private File parkAsUnsent(final File source) {
        try {
            final File dir = audioDir();
            // only one unsent recording is kept
            final String old = prefs().getString(PREF_UNSENT, "");
            if (old != null && !old.isEmpty()) new File(dir, old).delete();
            final File dst = new File(dir, "unsent_" + System.currentTimeMillis() + ".m4a");
            if (!source.renameTo(dst)) {
                copyFile(source, dst);
                source.delete();
            }
            prefs().edit().putString(PREF_UNSENT, dst.getName()).apply();
            return dst;
        } catch (Exception e) {
            return null;
        }
    }

    private File unsentFile() {
        final String name = prefs().getString(PREF_UNSENT, "");
        if (name == null || name.isEmpty()) return null;
        final File f = new File(audioDir(), name);
        if (!f.isFile()) {
            prefs().edit().remove(PREF_UNSENT).apply();
            return null;
        }
        return f;
    }

    private void transcribeUnsent() {
        final File f = unsentFile();
        if (f == null) {
            toast("No unsent recording");
            return;
        }
        if (mRecording || mProcessing) return;
        if (!checkReady()) return;
        stopPlayback();
        mProcessing = true;
        renderUi();
        transcribe(f);
    }

    private void transcribe(final File audioFile) {
        final String apiKey = prefs().getString(PREF_API_KEY, "");
        new Thread(new Runnable() {
            @Override
            public void run() {
                String text = null;
                String error = null;
                try {
                    final String boundary = "----HeliBoardVoice" + System.currentTimeMillis();
                    final String CRLF = "\r\n";
                    final HttpURLConnection conn =
                            (HttpURLConnection) new URL(API_URL).openConnection();
                    conn.setDoOutput(true);
                    conn.setRequestMethod("POST");
                    conn.setRequestProperty("Content-Type",
                            "multipart/form-data; boundary=" + boundary);
                    conn.setRequestProperty("Authorization", "Bearer " + apiKey);
                    conn.setConnectTimeout(15000);
                    conn.setReadTimeout(180000);

                    final DataOutputStream out = new DataOutputStream(conn.getOutputStream());
                    out.writeBytes("--" + boundary + CRLF);
                    out.writeBytes("Content-Disposition: form-data; name=\"model\"" + CRLF + CRLF);
                    out.writeBytes(MODEL + CRLF);
                    out.writeBytes("--" + boundary + CRLF);
                    out.writeBytes("Content-Disposition: form-data; name=\"response_format\"" + CRLF + CRLF);
                    out.writeBytes("json" + CRLF);
                    out.writeBytes("--" + boundary + CRLF);
                    out.writeBytes("Content-Disposition: form-data; name=\"file\"; filename=\""
                            + audioFile.getName() + "\"" + CRLF);
                    out.writeBytes("Content-Type: audio/mp4" + CRLF + CRLF);
                    final FileInputStream in = new FileInputStream(audioFile);
                    final byte[] buffer = new byte[8192];
                    int read;
                    while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
                    in.close();
                    out.writeBytes(CRLF + "--" + boundary + "--" + CRLF);
                    out.flush();
                    out.close();

                    final int code = conn.getResponseCode();
                    final InputStream responseStream =
                            code == HttpURLConnection.HTTP_OK ? conn.getInputStream() : conn.getErrorStream();
                    final StringBuilder response = new StringBuilder();
                    if (responseStream != null) {
                        final BufferedReader reader =
                                new BufferedReader(new InputStreamReader(responseStream));
                        String line;
                        while ((line = reader.readLine()) != null) response.append(line);
                        reader.close();
                    }
                    if (code == HttpURLConnection.HTTP_OK) {
                        text = extractTextFromJson(response.toString());
                        if (text == null || text.isEmpty()) error = "No transcription in response";
                    } else {
                        error = "HTTP " + code + ": " + response;
                    }
                } catch (Exception e) {
                    error = e.getClass().getSimpleName() + ": " + e.getMessage();
                }

                final String finalText = text;
                final String finalError = error;
                mHandler.post(new Runnable() {
                    @Override
                    public void run() {
                        mProcessing = false;
                        if (finalText != null && finalError == null) {
                            // keep the audio with the history entry, no longer "unsent"
                            final long epoch = System.currentTimeMillis();
                            final File kept = new File(audioDir(), epoch + ".m4a");
                            String audioName = "";
                            if (audioFile.renameTo(kept)) audioName = kept.getName();
                            final String unsentName = prefs().getString(PREF_UNSENT, "");
                            if (audioFile.getName().equals(unsentName)) {
                                prefs().edit().remove(PREF_UNSENT).apply();
                            }
                            saveToHistory(epoch, finalText, audioName);
                            if (mLatinIme.isInputViewShown()) {
                                mLatinIme.onTextInput(finalText);
                            } else {
                                toast("Transcription saved to history");
                            }
                        } else {
                            toast("Transcription failed: " + finalError
                                    + " — recording kept, long-press mic to retry");
                        }
                        if (isVoiceMode() && mLatinIme.isInputViewShown()) renderUi();
                        else dismissPopup();
                    }
                });
            }
        }).start();
    }

    // ---------- History storage ----------

    private File audioDir() {
        final File dir = new File(mLatinIme.getFilesDir(), AUDIO_DIR);
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    private List<Entry> loadHistory() {
        final List<Entry> out = new ArrayList<>();
        final String stored = prefs().getString(PREF_HISTORY, "");
        if (stored == null || stored.isEmpty()) return out;
        final long cutoff = System.currentTimeMillis() - HISTORY_MAX_AGE_MS;
        boolean changed = false;
        for (final String raw : stored.split(ENTRY_SEP, -1)) {
            if (raw.isEmpty()) continue;
            final String[] f = raw.split(FIELD_SEP, -1);
            final Entry e = new Entry();
            if (f.length >= 3) {
                try {
                    e.epoch = Long.parseLong(f[0]);
                } catch (NumberFormatException ex) {
                    e.epoch = parseLegacyDate(f[0]);
                }
                e.text = f[1];
                e.audio = f[2];
            } else if (f.length == 2) { // legacy "yyyy-MM-dd HH:mm" entries
                e.epoch = parseLegacyDate(f[0]);
                e.text = f[1];
                e.audio = "";
                changed = true;
            } else {
                continue;
            }
            if (e.epoch < cutoff) { // older than a month: drop, delete audio
                if (!e.audio.isEmpty()) new File(audioDir(), e.audio).delete();
                changed = true;
                continue;
            }
            out.add(e);
        }
        if (changed) writeHistory(out);
        return out;
    }

    private long parseLegacyDate(final String s) {
        try {
            final Date d = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).parse(s);
            if (d != null) return d.getTime();
        } catch (Exception ignored) {}
        return System.currentTimeMillis();
    }

    private void writeHistory(final List<Entry> entries) {
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < entries.size() && i < HISTORY_MAX_ENTRIES; i++) {
            final Entry e = entries.get(i);
            if (i > 0) sb.append(ENTRY_SEP);
            sb.append(e.epoch).append(FIELD_SEP)
              .append(e.text.replace(ENTRY_SEP, " ").replace(FIELD_SEP, " "))
              .append(FIELD_SEP).append(e.audio == null ? "" : e.audio);
        }
        prefs().edit().putString(PREF_HISTORY, sb.toString()).apply();
    }

    private void saveToHistory(final long epoch, final String text, final String audioName) {
        if (text == null || text.trim().isEmpty()) return;
        final List<Entry> entries = loadHistory();
        final Entry e = new Entry();
        e.epoch = epoch;
        e.text = text;
        e.audio = audioName == null ? "" : audioName;
        entries.add(0, e);
        // keep audio only for the newest AUDIO_KEEP entries
        int withAudio = 0;
        for (final Entry x : entries) {
            if (x.audio.isEmpty()) continue;
            withAudio++;
            if (withAudio > AUDIO_KEEP) {
                new File(audioDir(), x.audio).delete();
                x.audio = "";
            }
        }
        writeHistory(entries);
    }

    private void clearHistory() {
        for (final Entry e : loadHistory()) {
            if (!e.audio.isEmpty()) new File(audioDir(), e.audio).delete();
        }
        prefs().edit().remove(PREF_HISTORY).apply();
    }

    // ---------- Playback ----------

    private void togglePlayback(final File file, final Button button) {
        if (mPlayer != null && mPlayingBtn == button) {
            stopPlayback();
            return;
        }
        stopPlayback();
        try {
            mPlayer = new MediaPlayer();
            mPlayer.setDataSource(file.getAbsolutePath());
            mPlayer.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer mp) { stopPlayback(); }
            });
            mPlayer.prepare();
            mPlayer.start();
            mPlayingBtn = button;
            button.setText("■");
        } catch (Exception e) {
            stopPlayback();
            toast("Cannot play: " + e.getMessage());
        }
    }

    private void stopPlayback() {
        if (mPlayer != null) {
            try {
                mPlayer.stop();
            } catch (Exception ignored) {}
            mPlayer.release();
            mPlayer = null;
        }
        if (mPlayingBtn != null) {
            mPlayingBtn.setText("▶");
            mPlayingBtn = null;
        }
    }

    private String audioDuration(final File file) {
        try {
            final MediaPlayer mp = new MediaPlayer();
            mp.setDataSource(file.getAbsolutePath());
            mp.prepare();
            final int ms = mp.getDuration();
            mp.release();
            return formatTime(ms / 1000);
        } catch (Exception e) {
            return "";
        }
    }

    // ---------- History panel ----------

    /** Long-press mic: list past transcriptions and any unsent recording. */
    public void showHistory() {
        if (mRecording || mProcessing) return;
        if (mSearchActive) exitSearch();
        dismissPopup();
        final Context ctx = mLatinIme;
        final View anchor = KeyboardSwitcher.getInstance().getMainKeyboardView();
        if (anchor == null || anchor.getWindowToken() == null) return;

        final List<Entry> entries = loadHistory();
        final File unsent = unsentFile();

        final LinearLayout panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(Color.parseColor(PANEL_BG));
        panel.setClickable(true);
        panel.setPadding(dp(12), dp(8), dp(12), dp(8));

        // header: title, search, close
        final LinearLayout header = new LinearLayout(ctx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        final TextView title = new TextView(ctx);
        title.setText("Voice history");
        title.setTextColor(Color.parseColor(TEXT));
        title.setTextSize(16);
        final LinearLayout.LayoutParams titleParams =
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleParams.weight = 1f;
        title.setLayoutParams(titleParams);
        header.addView(title);
        if (!entries.isEmpty()) {
            header.addView(makeRoundIcon("🔍", KEY_SPECIAL, new View.OnClickListener() {
                @Override
                public void onClick(View v) { enterSearch(); }
            }));
        }
        header.addView(makeRoundIcon("✕", KEY_SPECIAL, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stopPlayback();
                if (isVoiceMode()) renderUi(); else dismissPopup();
            }
        }));
        panel.addView(header);

        final ScrollView scroll = new ScrollView(ctx);
        final LinearLayout list = new LinearLayout(ctx);
        list.setOrientation(LinearLayout.VERTICAL);

        if (unsent != null) {
            list.addView(makeUnsentCard(unsent));
        }

        if (entries.isEmpty() && unsent == null) {
            final TextView empty = new TextView(ctx);
            empty.setText("No transcriptions yet.\nTap the mic to dictate; long-press it to see history.");
            empty.setTextColor(Color.parseColor(TEXT_DIM));
            empty.setTextSize(14);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(24), 0, dp(24));
            list.addView(empty);
        } else {
            for (final Entry e : entries) list.addView(makeHistoryItem(e));
        }

        scroll.addView(list);
        final LinearLayout.LayoutParams scrollParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0);
        scrollParams.weight = 1f;
        scroll.setLayoutParams(scrollParams);
        panel.addView(scroll);

        // footer: voice mode toggle, clear
        final LinearLayout footer = new LinearLayout(ctx);
        footer.setOrientation(LinearLayout.HORIZONTAL);
        footer.setGravity(Gravity.CENTER);
        final LinearLayout.LayoutParams footerParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        footerParams.setMargins(0, dp(6), 0, 0);
        footer.setLayoutParams(footerParams);
        footer.addView(makePillButton(isVoiceMode() ? "⌨ Keyboard mode" : "🎤 Voice mode", KEY_SPECIAL,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        stopPlayback();
                        setVoiceMode(!isVoiceMode());
                        if (isVoiceMode()) renderUi(); else dismissPopup();
                    }
                }, 40));
        if (!entries.isEmpty()) {
            footer.addView(makePillButton("Clear", KEY_SPECIAL, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    stopPlayback();
                    clearHistory();
                    toast("History cleared");
                    if (isVoiceMode()) renderUi(); else dismissPopup();
                }
            }, 40));
        }
        panel.addView(footer);

        showOverKeyboard(panel, anchor);
    }

    private View makeUnsentCard(final File unsent) {
        final Context ctx = mLatinIme;
        final LinearLayout card = new LinearLayout(ctx);
        card.setOrientation(LinearLayout.HORIZONTAL);
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(dp(12), dp(8), dp(8), dp(8));
        final GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor("#3A2F2F"));
        bg.setCornerRadius(dp(10));
        bg.setStroke(dp(1), Color.parseColor(RECORD_RED));
        card.setBackground(bg);
        final LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardParams.setMargins(0, 0, 0, dp(8));
        card.setLayoutParams(cardParams);

        final TextView label = new TextView(ctx);
        final String dur = audioDuration(unsent);
        label.setText("Unsent recording" + (dur.isEmpty() ? "" : " · " + dur));
        label.setTextColor(Color.parseColor(TEXT));
        label.setTextSize(14);
        final LinearLayout.LayoutParams labelParams =
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        labelParams.weight = 1f;
        label.setLayoutParams(labelParams);
        card.addView(label);

        final Button play = makeRoundIcon("▶", KEY_SPECIAL, null);
        play.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) { togglePlayback(unsent, play); }
        });
        card.addView(play);
        card.addView(makePillButton("Transcribe", ACCENT, new View.OnClickListener() {
            @Override
            public void onClick(View v) { transcribeUnsent(); }
        }, 38));
        card.addView(makeRoundIcon("🗑", KEY_SPECIAL, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stopPlayback();
                unsent.delete();
                prefs().edit().remove(PREF_UNSENT).apply();
                showHistory();
            }
        }));
        return card;
    }

    private View makeHistoryItem(final Entry e) {
        final Context ctx = mLatinIme;
        final LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(8), dp(6), dp(8));
        final GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(CARD_BG));
        bg.setCornerRadius(dp(10));
        row.setBackground(bg);
        final LinearLayout.LayoutParams rowParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowParams.setMargins(0, 0, 0, dp(6));
        row.setLayoutParams(rowParams);

        final LinearLayout textCol = new LinearLayout(ctx);
        textCol.setOrientation(LinearLayout.VERTICAL);
        final LinearLayout.LayoutParams colParams =
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT);
        colParams.weight = 1f;
        textCol.setLayoutParams(colParams);
        final TextView ts = new TextView(ctx);
        ts.setText(new SimpleDateFormat("d MMM, HH:mm", Locale.getDefault()).format(new Date(e.epoch)));
        ts.setTextColor(Color.parseColor(TEXT_DIM));
        ts.setTextSize(10);
        textCol.addView(ts);
        final TextView txt = new TextView(ctx);
        txt.setText(e.text.length() > 140 ? e.text.substring(0, 140) + "…" : e.text);
        txt.setTextColor(Color.parseColor(TEXT));
        txt.setTextSize(14);
        txt.setMaxLines(3);
        textCol.addView(txt);
        textCol.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stopPlayback();
                mLatinIme.onTextInput(e.text);
                if (isVoiceMode()) renderUi(); else dismissPopup();
            }
        });
        row.addView(textCol);

        if (!e.audio.isEmpty()) {
            final File audio = new File(audioDir(), e.audio);
            if (audio.isFile()) {
                final Button play = makeRoundIcon("▶", KEY_SPECIAL, null);
                play.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) { togglePlayback(audio, play); }
                });
                row.addView(play);
            }
        }
        return row;
    }

    // ---------- History search (typed on the keyboard) ----------

    private void enterSearch() {
        stopPlayback();
        dismissPopup();
        mSearchActive = true;
        mQuery.setLength(0);
        renderSearchStrip();
    }

    private void exitSearch() {
        mSearchActive = false;
        mQuery.setLength(0);
        if (mSearchPopup != null) {
            try {
                mSearchPopup.dismiss();
            } catch (Exception ignored) {}
            mSearchPopup = null;
        }
    }

    /** Consumes key events while the search strip is open. Returns true if handled. */
    public boolean handleSearchEvent(final Event event) {
        if (!mSearchActive) return false;
        final int keyCode = event.getKeyCode();
        final int codePoint = event.getCodePoint();
        if (keyCode == KeyCode.VOICE_INPUT || keyCode == KeyCode.VOICE_HISTORY) {
            exitSearch();
            return false;
        }
        if (keyCode == KeyCode.DELETE) {
            if (mQuery.length() > 0) {
                mQuery.setLength(mQuery.length() - 1);
                renderSearchStrip();
            } else {
                exitSearch();
            }
            return true;
        }
        if (codePoint == 10 || codePoint == 13) { // enter closes search
            exitSearch();
            return true;
        }
        if (codePoint > 0) {
            mQuery.appendCodePoint(codePoint);
            renderSearchStrip();
            return true;
        }
        return false; // shift, symbols page etc. behave normally
    }

    private void renderSearchStrip() {
        if (mSearchPopup != null) {
            try {
                mSearchPopup.dismiss();
            } catch (Exception ignored) {}
            mSearchPopup = null;
        }
        final Context ctx = mLatinIme;
        final View anchor = KeyboardSwitcher.getInstance().getMainKeyboardView();
        if (anchor == null || anchor.getWindowToken() == null) return;

        final String q = mQuery.toString().toLowerCase(Locale.getDefault());
        final List<Entry> matches = new ArrayList<>();
        for (final Entry e : loadHistory()) {
            if (q.isEmpty() || e.text.toLowerCase(Locale.getDefault()).contains(q)) matches.add(e);
            if (matches.size() >= 20) break;
        }

        final LinearLayout strip = new LinearLayout(ctx);
        strip.setOrientation(LinearLayout.HORIZONTAL);
        strip.setGravity(Gravity.CENTER_VERTICAL);
        strip.setBackgroundColor(Color.parseColor(BAR_BG));
        strip.setPadding(dp(10), 0, dp(6), 0);
        strip.setClickable(true);

        final TextView query = new TextView(ctx);
        query.setText("🔍 " + mQuery + "▏");
        query.setTextColor(Color.parseColor(TEXT));
        query.setTextSize(15);
        query.setMaxWidth(dp(150));
        query.setSingleLine(true);
        strip.addView(query);

        final HorizontalScrollView scroller = new HorizontalScrollView(ctx);
        scroller.setHorizontalScrollBarEnabled(false);
        final LinearLayout.LayoutParams scrollParams =
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT);
        scrollParams.weight = 1f;
        scrollParams.setMargins(dp(8), 0, dp(4), 0);
        scroller.setLayoutParams(scrollParams);
        final LinearLayout chips = new LinearLayout(ctx);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setGravity(Gravity.CENTER_VERTICAL);
        if (matches.isEmpty()) {
            final TextView none = new TextView(ctx);
            none.setText("No matches");
            none.setTextColor(Color.parseColor(TEXT_DIM));
            none.setTextSize(13);
            chips.addView(none);
        }
        for (final Entry e : matches) {
            final String preview = e.text.length() > 40 ? e.text.substring(0, 40) + "…" : e.text;
            final Button chip = makePillButton(preview, CARD_BG, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    exitSearch();
                    mLatinIme.onTextInput(e.text);
                }
            }, 36);
            chip.setTextSize(13);
            chips.addView(chip);
        }
        scroller.addView(chips);
        strip.addView(scroller);

        strip.addView(makeRoundIcon("✕", KEY_SPECIAL, new View.OnClickListener() {
            @Override
            public void onClick(View v) { exitSearch(); }
        }));

        final int[] loc = new int[2];
        anchor.getLocationInWindow(loc);
        final int stripHeight = dp(52);
        mSearchPopup = new PopupWindow(strip, anchor.getWidth(), stripHeight);
        mSearchPopup.setClippingEnabled(false);
        mSearchPopup.showAtLocation(anchor, Gravity.NO_GRAVITY, loc[0], loc[1] - stripHeight);
    }

    // ---------- Recording / voice-mode UI ----------

    private int currentState() {
        if (mProcessing) return STATE_PROCESSING;
        if (mRecording) return STATE_RECORDING;
        return STATE_IDLE;
    }

    private void renderUi() {
        final int state = currentState();
        if (isVoiceMode()) {
            showPanel(state, true);
        } else if (state == STATE_IDLE) {
            dismissPopup();
        } else if (useFullScreenPanel()) {
            showPanel(state, false);
        } else {
            showBar(state);
        }
    }

    /** Inline Gboard-style bar over the toolbar area. */
    private void showBar(final int state) {
        dismissPopup();
        final Context ctx = mLatinIme;
        final View anchor = KeyboardSwitcher.getInstance().getMainKeyboardView();
        if (anchor == null || anchor.getWindowToken() == null) return;

        final LinearLayout outer = new LinearLayout(ctx);
        outer.setPadding(dp(8), dp(6), dp(8), dp(4));
        outer.setClickable(true);
        outer.setKeepScreenOn(state == STATE_RECORDING);

        final LinearLayout bar = new LinearLayout(ctx);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), 0, dp(10), 0);
        final GradientDrawable barBg = new GradientDrawable();
        barBg.setColor(Color.parseColor(BAR_BG));
        barBg.setCornerRadius(dp(28));
        bar.setBackground(barBg);
        bar.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(56)));

        if (state == STATE_PROCESSING) {
            bar.addView(makeSpinner(22, 12));
            bar.addView(makeText("Transcribing…", TEXT, 16));
        } else {
            bar.addView(makeDot(15));
            mTimerText = makeText("00:00", TEXT, 18);
            bar.addView(mTimerText);
            bar.addView(makeLevelContainer(true));
            addRecordingControls(bar, false);
        }

        outer.addView(bar);
        final int[] loc = new int[2];
        anchor.getLocationInWindow(loc);
        mPopup = new PopupWindow(outer, anchor.getWidth(), dp(66));
        mPopup.setClippingEnabled(false);
        mPopup.showAtLocation(anchor, Gravity.NO_GRAVITY, loc[0], loc[1]);
    }

    /** Full panel over the keys; with an icon row in voice-only mode. */
    private void showPanel(final int state, final boolean voiceMode) {
        dismissPopup();
        final Context ctx = mLatinIme;
        final View anchor = KeyboardSwitcher.getInstance().getMainKeyboardView();
        if (anchor == null || anchor.getWindowToken() == null) return;

        final LinearLayout panel = new LinearLayout(ctx);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(Color.parseColor(PANEL_BG));
        panel.setClickable(true);
        panel.setKeepScreenOn(state == STATE_RECORDING);
        panel.setPadding(dp(8), dp(4), dp(8), dp(8));

        if (voiceMode) {
            final LinearLayout icons = new LinearLayout(ctx);
            icons.setOrientation(LinearLayout.HORIZONTAL);
            icons.setGravity(Gravity.CENTER_VERTICAL);
            icons.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(44)));
            icons.addView(makeRoundIcon("⚙", KEY_SPECIAL, new View.OnClickListener() {
                @Override
                public void onClick(View v) { openSettings(); }
            }));
            icons.addView(makeRoundIcon("🕘", KEY_SPECIAL, new View.OnClickListener() {
                @Override
                public void onClick(View v) { showHistory(); }
            }));
            icons.addView(makeRoundIcon("🌐", KEY_SPECIAL, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    final InputMethodManager imm =
                            (InputMethodManager) mLatinIme.getSystemService(Context.INPUT_METHOD_SERVICE);
                    if (imm != null) imm.showInputMethodPicker();
                }
            }));
            final View spacer = new View(ctx);
            final LinearLayout.LayoutParams spacerParams = new LinearLayout.LayoutParams(0, 1);
            spacerParams.weight = 1f;
            spacer.setLayoutParams(spacerParams);
            icons.addView(spacer);
            final Button keyboardBtn = makePillButton("⌨ Keyboard", KEY_SPECIAL, new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (mRecording) return; // finish or cancel first
                    setVoiceMode(false);
                    dismissPopup();
                }
            }, 38);
            icons.addView(keyboardBtn);
            panel.addView(icons);
        }

        final LinearLayout content = new LinearLayout(ctx);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setGravity(Gravity.CENTER);
        final LinearLayout.LayoutParams contentParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0);
        contentParams.weight = 1f;
        content.setLayoutParams(contentParams);

        if (state == STATE_PROCESSING) {
            content.addView(makeSpinner(40, 0));
            final TextView status = makeText("Transcribing…", TEXT_DIM, 16);
            status.setPadding(0, dp(12), 0, 0);
            content.addView(status);
        } else if (state == STATE_RECORDING) {
            final LinearLayout statusRow = new LinearLayout(ctx);
            statusRow.setOrientation(LinearLayout.HORIZONTAL);
            statusRow.setGravity(Gravity.CENTER);
            statusRow.addView(makeDot(18));
            mTimerText = makeText("00:00", TEXT, 30);
            statusRow.addView(mTimerText);
            content.addView(statusRow);
            content.addView(makeLevelContainer(false));
            final LinearLayout controls = new LinearLayout(ctx);
            controls.setOrientation(LinearLayout.HORIZONTAL);
            controls.setGravity(Gravity.CENTER);
            final LinearLayout.LayoutParams controlsParams = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            controlsParams.setMargins(0, dp(16), 0, 0);
            controls.setLayoutParams(controlsParams);
            addRecordingControls(controls, true);
            content.addView(controls);
        } else { // idle, voice mode only
            content.addView(makePillButton("🎤 Start recording", ACCENT, new View.OnClickListener() {
                @Override
                public void onClick(View v) { onVoiceKey(); }
            }, 56));
            final File unsent = unsentFile();
            if (unsent != null) {
                final View card = makeUnsentCard(unsent);
                final LinearLayout.LayoutParams cardParams = (LinearLayout.LayoutParams) card.getLayoutParams();
                cardParams.setMargins(dp(4), dp(14), dp(4), 0);
                content.addView(card);
            } else {
                final TextView hint = makeText("🕘 history   ·   ⌨ back to typing", TEXT_DIM, 12);
                hint.setPadding(0, dp(12), 0, 0);
                content.addView(hint);
            }
        }
        panel.addView(content);
        if (voiceMode) panel.addView(makeKeyRow());
        showOverKeyboard(panel, anchor);
    }

    private void addRecordingControls(final LinearLayout parent, final boolean labeled) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            mPauseBtn = labeled
                    ? makePillButton(pauseLabel(), KEY_SPECIAL, null, 48)
                    : makeRoundIcon(pauseLabel(), KEY_SPECIAL, null);
            mPauseBtn.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) { togglePause(); }
            });
            parent.addView(mPauseBtn);
        }
        final View.OnClickListener cancel = new View.OnClickListener() {
            @Override
            public void onClick(View v) { cancel(); }
        };
        final View.OnClickListener done = new View.OnClickListener() {
            @Override
            public void onClick(View v) { finishRecording(); }
        };
        if (labeled) {
            parent.addView(makePillButton("✕ Cancel", KEY_SPECIAL, cancel, 48));
            parent.addView(makePillButton("✓ Done", ACCENT, done, 48));
        } else {
            parent.addView(makeRoundIcon("✕", KEY_SPECIAL, cancel));
            parent.addView(makeRoundIcon("✓", ACCENT, done));
        }
    }

    private void showOverKeyboard(final View content, final View anchor) {
        mPopup = new PopupWindow(content, anchor.getWidth(), anchor.getHeight());
        mPopup.setClippingEnabled(false);
        final int[] loc = new int[2];
        anchor.getLocationInWindow(loc);
        mPopup.showAtLocation(anchor, Gravity.NO_GRAVITY, loc[0], loc[1]);
    }

    private void openSettings() {
        try {
            final Intent intent = new Intent(mLatinIme, helium314.keyboard.settings.SettingsActivity.class);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            mLatinIme.startActivity(intent);
        } catch (Exception e) {
            toast("Cannot open settings");
        }
    }

    private void keepScreenOn(final boolean on) {
        try {
            final android.view.Window w = mLatinIme.getWindow().getWindow();
            if (w == null) return;
            if (on) w.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else w.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } catch (Exception ignored) {}
    }

    // ---------- Small view factories ----------

    private TextView makeText(final String text, final String color, final int sp) {
        final TextView t = new TextView(mLatinIme);
        t.setText(text);
        t.setTextColor(Color.parseColor(color));
        t.setTextSize(sp);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private TextView makeDot(final int sp) {
        final TextView dot = makeText("●", RECORD_RED, sp);
        dot.setPadding(0, 0, dp(10), 0);
        return dot;
    }

    private ProgressBar makeSpinner(final int sizeDp, final int marginEndDp) {
        final ProgressBar spinner = new ProgressBar(mLatinIme);
        final LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp));
        p.setMargins(0, 0, dp(marginEndDp), 0);
        p.gravity = Gravity.CENTER_HORIZONTAL;
        spinner.setLayoutParams(p);
        return spinner;
    }

    private View makeLevelContainer(final boolean inline) {
        final LinearLayout container = new LinearLayout(mLatinIme);
        container.setGravity(inline ? Gravity.CENTER_VERTICAL : Gravity.CENTER);
        final LinearLayout.LayoutParams p = inline
                ? new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT)
                : new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(26));
        if (inline) {
            p.weight = 1f;
            p.setMargins(dp(12), 0, dp(12), 0);
        }
        container.setLayoutParams(p);
        mLevelBar = new View(mLatinIme);
        mLevelBar.setLayoutParams(new LinearLayout.LayoutParams(dp(24), dp(inline ? 5 : 6)));
        final GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(ACCENT));
        bg.setCornerRadius(dp(3));
        mLevelBar.setBackground(bg);
        container.addView(mLevelBar);
        return container;
    }

    private Button makeRoundIcon(final String label, final String color,
            final View.OnClickListener listener) {
        final Button b = baseButton(label, 16);
        final GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(color));
        bg.setCornerRadius(dp(21));
        b.setBackground(bg);
        final LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(dp(42), dp(42));
        params.setMargins(dp(4), 0, dp(3), 0);
        b.setLayoutParams(params);
        if (listener != null) b.setOnClickListener(listener);
        return b;
    }

    private Button makePillButton(final String label, final String color,
            final View.OnClickListener listener, final int heightDp) {
        final Button b = baseButton(label, 15);
        b.setPadding(dp(16), 0, dp(16), 0);
        final GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.parseColor(color));
        bg.setCornerRadius(dp(heightDp / 2));
        b.setBackground(bg);
        final LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(heightDp));
        params.setMargins(dp(4), 0, dp(4), 0);
        b.setLayoutParams(params);
        if (listener != null) b.setOnClickListener(listener);
        return b;
    }

    private Button baseButton(final String label, final int sp) {
        final Button b = new Button(mLatinIme);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(sp);
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setStateListAnimator(null);
        b.setElevation(0);
        b.setSingleLine(true);
        return b;
    }

    private void dismissPopup() {
        if (mPopup != null) {
            try {
                mPopup.dismiss();
            } catch (Exception ignored) {}
            mPopup = null;
        }
        mTimerText = null;
        mLevelBar = null;
        mPauseBtn = null;
    }

    private void releaseRecorder() {
        if (mRecorder != null) {
            try {
                mRecorder.release();
            } catch (Exception ignored) {}
            mRecorder = null;
        }
    }

    private static void copyFile(final File from, final File to) throws Exception {
        try (InputStream in = new FileInputStream(from);
                OutputStream out = new FileOutputStream(to)) {
            final byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) out.write(buffer, 0, read);
        }
    }

    private static String formatTime(final long seconds) {
        return String.format(Locale.US, "%02d:%02d", seconds / 60, seconds % 60);
    }

    private static String extractTextFromJson(final String json) {
        final int textIndex = json.indexOf("\"text\"");
        if (textIndex == -1) return null;
        final int colonIndex = json.indexOf(":", textIndex);
        final int startQuote = json.indexOf("\"", colonIndex);
        if (startQuote == -1) return null;
        final StringBuilder text = new StringBuilder();
        for (int i = startQuote + 1; i < json.length(); i++) {
            final char c = json.charAt(i);
            if (c == '"') return text.toString();
            if (c == '\\' && i + 1 < json.length()) {
                final char next = json.charAt(++i);
                switch (next) {
                    case 'n': text.append('\n'); break;
                    case 't': text.append('\t'); break;
                    case 'r': text.append('\r'); break;
                    case 'u':
                        if (i + 4 < json.length()) {
                            text.append((char) Integer.parseInt(json.substring(i + 1, i + 5), 16));
                            i += 4;
                        }
                        break;
                    default: text.append(next); break;
                }
            } else {
                text.append(c);
            }
        }
        return null;
    }

    private void toast(final String message) {
        Toast.makeText(mLatinIme, message, Toast.LENGTH_LONG).show();
    }

    private int dp(final int value) {
        return (int) (value * mLatinIme.getResources().getDisplayMetrics().density);
    }
}

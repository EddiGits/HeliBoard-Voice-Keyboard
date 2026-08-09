// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * On-device streaming speech recognition for the mic key, built on sherpa-onnx.
 * The model (a small English streaming zipformer, ~45 MB) is downloaded once
 * into app-private storage; afterwards recognition is fully offline. Text is
 * delivered incrementally: partial results while speaking, a committed segment
 * at each detected end of utterance, and the remainder on stop().
 */
object SherpaStt {
    private const val MODEL_DIR = "sherpa-onnx-streaming-zipformer-en-20M-2023-02-17"
    private const val BASE_URL =
        "https://huggingface.co/csukuangfj/$MODEL_DIR/resolve/main"
    private const val SAMPLE_RATE = 16000

    // name -> expected size, used both for the download and the installed check
    private val MODEL_FILES = linkedMapOf(
        "encoder-epoch-99-avg-1.int8.onnx" to 42845182L,
        "decoder-epoch-99-avg-1.onnx" to 2092272L,
        "joiner-epoch-99-avg-1.int8.onnx" to 259572L,
        "tokens.txt" to 5048L,
    )

    const val MODEL_SIZE_MB = 45
    const val DOWNLOAD_CANCELLED = "cancelled"

    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var recognizer: OnlineRecognizer? = null
    @Volatile
    private var downloading = false
    @Volatile
    private var downloadCancelled = false

    @JvmStatic
    fun cancelDownload() {
        downloadCancelled = true
    }

    interface DownloadListener {
        fun onProgress(percent: Int)
        fun onDone()
        fun onError(message: String)
    }

    interface SessionListener {
        /** Uncommitted text of the current utterance, updated while speaking. */
        fun onPartialText(text: String)
        /** A finished utterance; commit it to the editor. */
        fun onSegmentText(text: String)
        /** Text still pending when the session was stopped (may be empty). */
        fun onFinalText(text: String)
        /** Microphone level in 0..1 for the meter. */
        fun onAudioLevel(level: Float)
        fun onError(message: String)
    }

    private fun modelDir(context: Context) = File(context.filesDir, MODEL_DIR)

    @JvmStatic
    fun isModelInstalled(context: Context): Boolean {
        val dir = modelDir(context)
        return MODEL_FILES.all { (name, size) -> File(dir, name).length() == size }
    }

    /** Downloads missing model files; listener is called on the main thread. */
    @JvmStatic
    fun downloadModel(context: Context, listener: DownloadListener) {
        if (downloading) return
        downloading = true
        downloadCancelled = false
        val appContext = context.applicationContext
        thread(name = "SherpaModelDownload") {
            try {
                val dir = modelDir(appContext)
                dir.mkdirs()
                val totalBytes = MODEL_FILES.values.sum()
                var doneBytes = 0L
                for ((name, expectedSize) in MODEL_FILES) {
                    val target = File(dir, name)
                    if (target.length() == expectedSize) {
                        doneBytes += expectedSize
                        continue
                    }
                    val tmp = File(dir, "$name.part")
                    val conn = URL("$BASE_URL/$name").openConnection() as HttpURLConnection
                    conn.connectTimeout = 15000
                    conn.readTimeout = 60000
                    try {
                        if (conn.responseCode != HttpURLConnection.HTTP_OK)
                            throw Exception("HTTP " + conn.responseCode + " for " + name)
                        conn.inputStream.use { input ->
                            tmp.outputStream().use { output ->
                                val buffer = ByteArray(65536)
                                var lastPercent = -1
                                while (true) {
                                    if (downloadCancelled) throw Exception(DOWNLOAD_CANCELLED)
                                    val read = input.read(buffer)
                                    if (read == -1) break
                                    output.write(buffer, 0, read)
                                    doneBytes += read
                                    val percent = (doneBytes * 100 / totalBytes).toInt()
                                    if (percent != lastPercent) {
                                        lastPercent = percent
                                        mainHandler.post { listener.onProgress(percent) }
                                    }
                                }
                            }
                        }
                    } finally {
                        conn.disconnect()
                    }
                    if (tmp.length() != expectedSize) {
                        tmp.delete()
                        throw Exception("Size mismatch for $name")
                    }
                    if (!tmp.renameTo(target))
                        throw Exception("Could not save $name")
                }
                mainHandler.post { listener.onDone() }
            } catch (e: Exception) {
                mainHandler.post { listener.onError(e.message ?: e.javaClass.simpleName) }
            } finally {
                downloading = false
            }
        }
    }

    private fun getOrCreateRecognizer(context: Context): OnlineRecognizer {
        recognizer?.let { return it }
        synchronized(this) {
            recognizer?.let { return it }
            val dir = modelDir(context).absolutePath
            val config = OnlineRecognizerConfig(
                modelConfig = OnlineModelConfig(
                    transducer = OnlineTransducerModelConfig(
                        encoder = "$dir/encoder-epoch-99-avg-1.int8.onnx",
                        decoder = "$dir/decoder-epoch-99-avg-1.onnx",
                        joiner = "$dir/joiner-epoch-99-avg-1.int8.onnx",
                    ),
                    tokens = "$dir/tokens.txt",
                    modelType = "zipformer",
                    numThreads = 2,
                ),
                enableEndpoint = true,
            )
            val created = OnlineRecognizer(null, config)
            recognizer = created
            return created
        }
    }

    /**
     * A single dictation session: opens the microphone, streams samples into
     * the recognizer, and reports text through the listener (on the main
     * thread). Create with [startSession]; end with [stop] or [cancel].
     */
    class Session internal constructor(
        private val context: Context,
        private val listener: SessionListener,
    ) {
        @Volatile private var running = true
        @Volatile private var discard = false
        @Volatile var paused = false
        private var worker: Thread? = null

        internal fun start() {
            worker = thread(name = "SherpaSttSession") { run() }
        }

        /** Stops recording; onFinalText is delivered once decoding finishes. */
        fun stop() {
            running = false
        }

        /** Stops recording and drops any pending text. */
        fun cancel() {
            discard = true
            running = false
        }

        private fun run() {
            val recognizer: OnlineRecognizer
            try {
                recognizer = getOrCreateRecognizer(context)
            } catch (e: Exception) {
                fail("Could not load voice model: " + e.message)
                return
            }
            if (!running) return

            val minBufferSize = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val audioRecord: AudioRecord
            try {
                audioRecord = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBufferSize * 2, SAMPLE_RATE) // >= 0.5 s
                )
            } catch (e: Exception) {
                fail("Microphone unavailable: " + e.message)
                return
            }
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord.release()
                fail("Microphone unavailable")
                return
            }

            val stream = recognizer.createStream()
            try {
                audioRecord.startRecording()
                val buffer = ShortArray(SAMPLE_RATE / 10) // 100 ms
                while (running) {
                    val read = audioRecord.read(buffer, 0, buffer.size)
                    if (read <= 0) continue
                    if (paused) {
                        post { listener.onAudioLevel(0f) }
                        continue
                    }
                    var maxAbs = 0
                    val samples = FloatArray(read) {
                        val s = buffer[it].toInt()
                        if (s > maxAbs) maxAbs = s else if (-s > maxAbs) maxAbs = -s
                        s / 32768.0f
                    }
                    post { listener.onAudioLevel(maxAbs / 32768.0f) }

                    stream.acceptWaveform(samples, SAMPLE_RATE)
                    while (recognizer.isReady(stream)) recognizer.decode(stream)

                    if (recognizer.isEndpoint(stream)) {
                        val text = recognizer.getResult(stream).text.trim()
                        recognizer.reset(stream)
                        if (text.isNotEmpty()) post { listener.onSegmentText(text) }
                        post { listener.onPartialText("") }
                    } else {
                        val text = recognizer.getResult(stream).text
                        post { listener.onPartialText(text) }
                    }
                }
                audioRecord.stop()
                if (!discard) {
                    // half a second of silence gives the model right context for the last word
                    stream.acceptWaveform(FloatArray(SAMPLE_RATE / 2), SAMPLE_RATE)
                    stream.inputFinished()
                    while (recognizer.isReady(stream)) recognizer.decode(stream)
                    val text = recognizer.getResult(stream).text.trim()
                    post { listener.onFinalText(text) }
                }
            } catch (e: Exception) {
                fail(e.message ?: e.javaClass.simpleName)
            } finally {
                try {
                    audioRecord.release()
                } catch (ignored: Exception) {}
                stream.release()
            }
        }

        private fun fail(message: String) {
            if (!discard) post { listener.onError(message) }
        }

        private fun post(block: () -> Unit) {
            if (!discard) mainHandler.post { if (!discard) block() }
        }
    }

    /** Model must be installed (see [isModelInstalled]) before calling this. */
    @JvmStatic
    fun startSession(context: Context, listener: SessionListener): Session {
        val session = Session(context.applicationContext, listener)
        session.start()
        return session
    }
}

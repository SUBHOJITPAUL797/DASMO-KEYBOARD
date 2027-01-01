// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice.tinyasr

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import helium314.keyboard.latin.R
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.voice.SpeechRecognitionManager
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * On-device streaming speech-to-text powered by Telegram's TinyASR (`libtinyasr_jni.so`).
 * Captures 16 kHz mono PCM via AudioRecord, runs live streaming + second-pass inference
 * on a dedicated big-core-pinned worker thread, and reports callbacks on the main thread.
 */
class TinyAsrSpeechRecognizer(
    private val context: Context,
    private val listener: SpeechRecognitionManager.Callback
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TinyAsrWorker").apply { priority = Thread.NORM_PRIORITY + 1 }
    }

    @Volatile
    private var modelsPtr: Long = 0L

    @Volatile
    private var threadPinned: Boolean = false

    @Volatile
    private var pinnedBigCores: Int = 0

    @Volatile
    private var audioThread: Thread? = null

    private val isRecording = AtomicBoolean(false)
    private val isCancelled = AtomicBoolean(false)
    private val isDestroyed = AtomicBoolean(false)
    private val sessionCounter = AtomicLong(0L)
    private val activeSessionId = AtomicLong(0L)

    @Volatile
    var isListening: Boolean = false
        private set

    fun startListening(languageCode: String = "bn") {
        if (isDestroyed.get()) return
        if (!TinyAsrNative.isLibraryLoaded) {
            postError(0, context.getString(R.string.tinyasr_error_unavailable))
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            postError(0, context.getString(R.string.voice_translate_permission_required))
            return
        }

        // Stop any prior recording cleanly (discarding previous unfinished audio)
        cancelInternal(notifyStopped = false)

        val mySessionId = sessionCounter.incrementAndGet()
        activeSessionId.set(mySessionId)
        isCancelled.set(false)
        isRecording.set(true)
        isListening = true

        val audioQueue = LinkedBlockingQueue<FloatArray>(MAX_QUEUED_CHUNKS)

        workerExecutor.execute {
            if (isDestroyed.get() || activeSessionId.get() != mySessionId) {
                return@execute
            }

            if (!threadPinned) {
                val bigCores = try {
                    TinyAsrNative.nativePinThreadToBigCores()
                } catch (_: Throwable) {
                    0
                }
                pinnedBigCores = bigCores
                threadPinned = true
                Log.i(TAG, "TinyASR worker thread pinned to $bigCores big core(s)")
            }

            if (!ensureModelLoaded(mySessionId)) {
                isRecording.set(false)
                if (activeSessionId.get() == mySessionId) {
                    isListening = false
                }
                return@execute
            }

            val currentModels = modelsPtr
            if (currentModels == 0L || activeSessionId.get() != mySessionId) {
                return@execute
            }

            val sessionPtr = TinyAsrNative.nativeSessionNew(currentModels, languageCode, 0, 0)
            if (sessionPtr == 0L) {
                val err = TinyAsrNative.lastError()
                Log.e(TAG, "nativeSessionNew($languageCode) failed: $err")
                isRecording.set(false)
                if (activeSessionId.get() == mySessionId) {
                    isListening = false
                    postError(mySessionId, context.getString(R.string.tinyasr_error_init, err.ifBlank { "session" }))
                }
                return@execute
            }

            val parser = TinyAsrEventParser()
            var speechSignaled = false
            var lastPreview = ""

            try {
                // Launch microphone capture on its own thread so re-decodes never drop samples
                val captureThread = Thread({
                    runAudioCaptureLoop(mySessionId, audioQueue)
                }, "TinyAsrAudio")
                audioThread = captureThread
                captureThread.start()

                while (activeSessionId.get() == mySessionId && !isCancelled.get()) {
                    val chunk = audioQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    if (chunk === END_OF_AUDIO) {
                        break
                    }
                    if (chunk.isEmpty()) continue

                    if (!speechSignaled) {
                        val rms = computeRms(chunk)
                        if (rms > SPEECH_RMS_THRESHOLD) {
                            speechSignaled = true
                            mainHandler.post {
                                if (activeSessionId.get() == mySessionId && isListening) {
                                    listener.onBeginningOfSpeech()
                                }
                            }
                        }
                    }

                    val json = TinyAsrNative.sessionPushJson(sessionPtr, chunk, chunk.size)
                    if (parser.applyEvents(json)) {
                        val preview = parser.previewText
                        if (preview.isNotBlank() && preview != lastPreview) {
                            lastPreview = preview
                            mainHandler.post {
                                if (activeSessionId.get() == mySessionId && !isCancelled.get()) {
                                    listener.onPartialResult(preview)
                                }
                            }
                        }
                    }
                }

                if (activeSessionId.get() == mySessionId && !isCancelled.get()) {
                    // Flush remaining buffered chunks before calling finish
                    while (true) {
                        val remaining = audioQueue.poll() ?: break
                        if (remaining === END_OF_AUDIO || remaining.isEmpty()) continue
                        val json = TinyAsrNative.sessionPushJson(sessionPtr, remaining, remaining.size)
                        parser.applyEvents(json)
                    }

                    val finalJson = TinyAsrNative.sessionFinishJson(sessionPtr)
                    parser.applyEvents(finalJson)
                    val transcript = parser.finalText.trim()

                    mainHandler.post {
                        if (activeSessionId.get() == mySessionId && !isCancelled.get()) {
                            isListening = false
                            listener.onFinalResult(transcript)
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "TinyASR worker loop error", t)
                if (activeSessionId.get() == mySessionId && !isCancelled.get()) {
                    isListening = false
                    postError(mySessionId, context.getString(R.string.tinyasr_error_init, t.localizedMessage ?: "runtime"))
                }
            } finally {
                isRecording.set(false)
                audioThread = null
                TinyAsrNative.nativeSessionFree(sessionPtr)
            }
        }
    }

    /**
     * Stops capturing microphone audio and triggers TinyASR's final second-pass decode,
     * which emits [SpeechRecognitionManager.Callback.onFinalResult].
     */
    fun stopListening() {
        isListening = false
        isRecording.set(false)
    }

    /**
     * Immediately aborts the current recognition session without emitting a final result.
     */
    fun cancel() {
        cancelInternal(notifyStopped = true)
    }

    private fun cancelInternal(notifyStopped: Boolean) {
        isCancelled.set(true)
        isRecording.set(false)
        isListening = false
        activeSessionId.incrementAndGet()
        if (notifyStopped) {
            mainHandler.post { listener.onStopped() }
        }
    }

    fun releaseModel() {
        if (isDestroyed.get()) return
        workerExecutor.execute {
            val ptr = modelsPtr
            if (ptr != 0L) {
                modelsPtr = 0L
                TinyAsrNative.nativeFree(ptr)
                Log.i(TAG, "Released TinyASR native models from memory")
            }
        }
    }

    fun destroy() {
        if (isDestroyed.getAndSet(true)) return
        cancelInternal(notifyStopped = false)
        workerExecutor.execute {
            val ptr = modelsPtr
            if (ptr != 0L) {
                modelsPtr = 0L
                TinyAsrNative.nativeFree(ptr)
            }
        }
        workerExecutor.shutdown()
    }

    private fun ensureModelLoaded(mySessionId: Long): Boolean {
        if (modelsPtr != 0L) return true
        val paths = TinyAsrModelManager.getModelPaths(context)
        if (paths == null || !TinyAsrModelManager.isModelReady(context)) {
            postError(mySessionId, context.getString(R.string.tinyasr_model_missing))
            return false
        }

        mainHandler.post {
            if (activeSessionId.get() == mySessionId && !isCancelled.get()) {
                listener.onPartialResult(context.getString(R.string.tinyasr_status_loading))
            }
        }

        val threads = if (pinnedBigCores > 0) pinnedBigCores.coerceIn(1, 4) else 2

        val loaded = TinyAsrNative.nativeLoadFile(
            paths.asrFile.absolutePath,
            paths.vadFile.absolutePath,
            paths.paraFile?.absolutePath,
            threads
        )
        if (loaded == 0L) {
            val err = TinyAsrNative.lastError()
            Log.e(TAG, "Corrupt or incompatible TinyASR model, deleting for re-download: $err")
            TinyAsrModelManager.deleteModels(context)
            postError(mySessionId, context.getString(R.string.tinyasr_error_corrupt))
            return false
        }

        modelsPtr = loaded
        return true
    }

    @SuppressLint("MissingPermission")
    private fun runAudioCaptureLoop(mySessionId: Long, queue: LinkedBlockingQueue<FloatArray>) {
        val minBufBytes = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        val bufferSizeBytes = maxOf(minBufBytes * 2, CHUNK_SAMPLES * 2 * 4)

        val recorder = createAudioRecord(bufferSizeBytes)
        if (recorder == null) {
            isRecording.set(false)
            if (activeSessionId.get() == mySessionId && !isCancelled.get()) {
                isListening = false
                postError(mySessionId, context.getString(R.string.tinyasr_error_mic))
            }
            queue.offer(END_OF_AUDIO)
            return
        }

        val shortBuf = ShortArray(CHUNK_SAMPLES)
        val startMs = System.currentTimeMillis()
        var lastRmsPostMs = 0L

        try {
            recorder.startRecording()
            mainHandler.post {
                if (activeSessionId.get() == mySessionId && isListening && !isCancelled.get()) {
                    listener.onReady()
                }
            }

            while (isRecording.get() && activeSessionId.get() == mySessionId && !isCancelled.get()) {
                if (System.currentTimeMillis() - startMs >= MAX_RECORDING_MS) {
                    isRecording.set(false)
                    break
                }

                val readCount = recorder.read(shortBuf, 0, shortBuf.size)
                if (readCount <= 0) {
                    if (readCount < 0) {
                        Log.w(TAG, "AudioRecord.read returned error code $readCount")
                        break
                    }
                    continue
                }

                val pcm = FloatArray(readCount)
                var sumSq = 0.0
                for (i in 0 until readCount) {
                    val sample = shortBuf[i] / 32768.0f
                    pcm[i] = sample
                    sumSq += (sample * sample).toDouble()
                }

                val nowMs = System.currentTimeMillis()
                if (nowMs - lastRmsPostMs >= 100L) {
                    lastRmsPostMs = nowMs
                    val rms = sqrt(sumSq / readCount.coerceAtLeast(1)).toFloat()
                    val rmsDb = (20.0 * log10(rms.coerceAtLeast(1e-4f).toDouble())).toFloat()
                    mainHandler.post {
                        if (activeSessionId.get() == mySessionId && isListening) {
                            listener.onRmsChanged(rmsDb)
                        }
                    }
                }

                if (!queue.offer(pcm)) {
                    queue.poll()
                    queue.offer(pcm)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "Audio capture error", t)
            if (activeSessionId.get() == mySessionId && !isCancelled.get()) {
                postError(mySessionId, context.getString(R.string.tinyasr_error_mic))
            }
        } finally {
            try {
                if (recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            } catch (_: Throwable) {}
            try {
                recorder.release()
            } catch (_: Throwable) {}

            if (!isCancelled.get() && activeSessionId.get() == mySessionId) {
                if (!queue.offer(END_OF_AUDIO)) {
                    queue.poll()
                    queue.offer(END_OF_AUDIO)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(bufferSizeBytes: Int): AudioRecord? {
        val sources = intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        for (source in sources) {
            try {
                val record = AudioRecord(
                    source,
                    SAMPLE_RATE_HZ,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferSizeBytes
                )
                if (record.state == AudioRecord.STATE_INITIALIZED) {
                    return record
                }
                record.release()
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to init AudioRecord with source=$source", t)
            }
        }
        return null
    }

    private fun computeRms(pcm: FloatArray): Float {
        var sumSq = 0.0
        for (v in pcm) sumSq += (v * v).toDouble()
        return sqrt(sumSq / pcm.size.coerceAtLeast(1)).toFloat()
    }

    private fun postError(sessionId: Long, message: String) {
        mainHandler.post {
            if (sessionId == 0L || activeSessionId.get() == sessionId) {
                listener.onError(0, message)
            }
        }
    }

    companion object {
        private const val TAG = "TinyAsrRecognizer"
        private const val SAMPLE_RATE_HZ = 16_000
        private const val CHUNK_SAMPLES = 1_600 // 100 ms per chunk at 16 kHz
        private const val MAX_QUEUED_CHUNKS = 400 // Up to 40 s queued safely
        private const val MAX_RECORDING_MS = 60_000L // Safety limit: 60 s per dictation
        private const val SPEECH_RMS_THRESHOLD = 0.015f
        private val END_OF_AUDIO = FloatArray(0)
    }
}

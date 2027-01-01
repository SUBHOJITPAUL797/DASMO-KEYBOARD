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
 * Supports Bengali (`bn`), English (`en`), Hindi (`hi`), and `"auto"` spoken language detection
 * via `tinylid` across whichever language packs are installed on the device.
 *
 * Keeps at most one ASR model loaded in RAM (~120 MiB) at a time.
 */
class TinyAsrSpeechRecognizer(
    private val context: Context,
    private val listener: SpeechRecognitionManager.Callback
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val workerExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "TinyAsrWorker").apply { priority = Thread.NORM_PRIORITY + 1 }
    }

    var onLanguageDetected: ((String) -> Unit)? = null

    @Volatile
    private var modelsPtr: Long = 0L

    @Volatile
    private var loadedModelLang: String? = null

    @Volatile
    private var lidPtr: Long = 0L

    @Volatile
    private var threadPinned: Boolean = false

    @Volatile
    private var pinnedBigCores: Int = 0

    @Volatile
    var lastDetectedLanguage: String = TinyAsrModelManager.CODE_BN
        private set

    private val isRecording = AtomicBoolean(false)
    private val isCancelled = AtomicBoolean(false)
    private val isDestroyed = AtomicBoolean(false)
    private val sessionCounter = AtomicLong(0L)
    private val activeSessionId = AtomicLong(0L)

    @Volatile
    var isListening: Boolean = false
        private set

    /**
     * Starts offline dictation.
     * Pass `"auto"` to auto-detect among all installed packs via `tinylid`, or a specific code (`"bn"`, `"en"`, `"hi"`).
     */
    fun startListening(languageCode: String = "auto") {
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

        val installed = TinyAsrModelManager.getInstalledLanguages(context)
        if (installed.isEmpty()) {
            postError(0, context.getString(R.string.tinyasr_model_missing))
            return
        }

        val useAutoDetect = languageCode.equals("auto", ignoreCase = true) &&
            installed.size >= 2 &&
            TinyAsrModelManager.isLidReady(context)

        val initialLang = when {
            !languageCode.equals("auto", ignoreCase = true) && languageCode in installed -> languageCode
            lastDetectedLanguage in installed -> lastDetectedLanguage
            else -> installed.first()
        }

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

            if (useAutoDetect) {
                ensureLidLoaded(initialLang)
            }

            var currentLang = initialLang
            var lidLocked = !useAutoDetect || lidPtr == 0L
            val candidatesCsv = installed.joinToString(",")
            val bufferedChunks = if (!lidLocked) ArrayList<FloatArray>(80) else null
            var bufferedSamples = 0
            var nextLidCheckSample = LID_CHECK_1_SAMPLES
            var speechSignaled = false
            var lastPreview = ""
            var sessionPtr = 0L
            var parser = TinyAsrEventParser()

            // Start microphone immediately so early syllables are captured while model/LID warms up
            val captureThread = Thread({
                runAudioCaptureLoop(mySessionId, audioQueue)
            }, "TinyAsrAudio")
            captureThread.start()

            fun openSessionFor(lang: String): Long {
                if (!ensureModelLoaded(mySessionId, lang)) return 0L
                val ptr = TinyAsrNative.nativeSessionNew(modelsPtr, lang, 0, 0)
                if (ptr == 0L) {
                    val err = TinyAsrNative.lastError()
                    Log.e(TAG, "nativeSessionNew($lang) failed: $err")
                    postError(mySessionId, context.getString(R.string.tinyasr_error_init, err.ifBlank { "session" }))
                }
                return ptr
            }

            fun notifyLang(lang: String) {
                lastDetectedLanguage = lang
                mainHandler.post {
                    if (activeSessionId.get() == mySessionId && !isCancelled.get()) {
                        onLanguageDetected?.invoke(lang)
                    }
                }
            }

            try {
                // If not auto-detecting, open the model/session immediately
                if (lidLocked) {
                    notifyLang(currentLang)
                    sessionPtr = openSessionFor(currentLang)
                    if (sessionPtr == 0L) {
                        isRecording.set(false)
                        if (activeSessionId.get() == mySessionId) isListening = false
                        return@execute
                    }
                }

                while (activeSessionId.get() == mySessionId && !isCancelled.get()) {
                    val chunk = audioQueue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                    if (chunk === END_OF_AUDIO) break
                    if (chunk.isEmpty()) continue

                    if (!speechSignaled && computeRms(chunk) > SPEECH_RMS_THRESHOLD) {
                        speechSignaled = true
                        mainHandler.post {
                            if (activeSessionId.get() == mySessionId && isListening) {
                                listener.onBeginningOfSpeech()
                            }
                        }
                    }

                    if (!lidLocked && bufferedChunks != null) {
                        // Buffer audio for tinylid until confident (max ~20 s retained)
                        if (bufferedSamples < MAX_LID_BUFFER_SAMPLES) {
                            bufferedChunks.add(chunk)
                            bufferedSamples += chunk.size
                        }

                        if (bufferedSamples >= nextLidCheckSample) {
                            val combined = flattenChunks(bufferedChunks, bufferedSamples)
                            val detected = TinyAsrNative.lidDetect(lidPtr, combined, combined.size, candidatesCsv)
                            val seconds = bufferedSamples.toFloat() / SAMPLE_RATE_HZ.toFloat()
                            val minProb = TinyAsrModelManager.minLidProbabilityForDuration(seconds, isFinal = false)

                            if (detected != null && detected.second >= minProb && detected.first in installed) {
                                currentLang = detected.first
                                lidLocked = true
                                Log.i(TAG, "tinylid locked '$currentLang' (p=${detected.second}, ${seconds}s)")
                                notifyLang(currentLang)
                                sessionPtr = openSessionFor(currentLang)
                                if (sessionPtr == 0L) {
                                    isRecording.set(false)
                                    if (activeSessionId.get() == mySessionId) isListening = false
                                    return@execute
                                }
                                // Replay all buffered audio so zero syllables are lost
                                for (bChunk in bufferedChunks) {
                                    if (activeSessionId.get() != mySessionId || isCancelled.get()) break
                                    val json = TinyAsrNative.sessionPushJson(sessionPtr, bChunk, bChunk.size)
                                    parser.applyEvents(json)
                                }
                                bufferedChunks.clear()
                                val preview = parser.previewText
                                if (preview.isNotBlank()) {
                                    lastPreview = preview
                                    mainHandler.post {
                                        if (activeSessionId.get() == mySessionId && !isCancelled.get()) {
                                            listener.onPartialResult(formatPreview(currentLang, preview))
                                        }
                                    }
                                }
                            } else {
                                nextLidCheckSample = when {
                                    nextLidCheckSample < LID_CHECK_2_SAMPLES -> LID_CHECK_2_SAMPLES
                                    nextLidCheckSample < LID_CHECK_3_SAMPLES -> LID_CHECK_3_SAMPLES
                                    else -> LID_CHECK_3_SAMPLES + SAMPLE_RATE_HZ * 5
                                }
                            }
                        }
                        continue
                    }

                    // Normal live streaming into the locked session
                    val json = TinyAsrNative.sessionPushJson(sessionPtr, chunk, chunk.size)
                    if (parser.applyEvents(json)) {
                        val preview = parser.previewText
                        if (preview.isNotBlank() && preview != lastPreview) {
                            lastPreview = preview
                            val display = if (useAutoDetect) formatPreview(currentLang, preview) else preview
                            mainHandler.post {
                                if (activeSessionId.get() == mySessionId && !isCancelled.get()) {
                                    listener.onPartialResult(display)
                                }
                            }
                        }
                    }
                }

                if (activeSessionId.get() == mySessionId && !isCancelled.get()) {
                    // Drain any remaining queued audio
                    while (true) {
                        val remaining = audioQueue.poll() ?: break
                        if (remaining === END_OF_AUDIO || remaining.isEmpty()) continue
                        if (!lidLocked && bufferedChunks != null) {
                            if (bufferedSamples < MAX_LID_BUFFER_SAMPLES) {
                                bufferedChunks.add(remaining)
                                bufferedSamples += remaining.size
                            }
                        } else if (sessionPtr != 0L) {
                            val json = TinyAsrNative.sessionPushJson(sessionPtr, remaining, remaining.size)
                            parser.applyEvents(json)
                        }
                    }

                    // Short utterance ended before live lock: run final tinylid pass now
                    if (!lidLocked && bufferedChunks != null && bufferedSamples > 0) {
                        val combined = flattenChunks(bufferedChunks, bufferedSamples)
                        val detected = TinyAsrNative.lidDetect(lidPtr, combined, combined.size, candidatesCsv)
                        val minFinalProb = TinyAsrModelManager.minLidProbabilityForDuration(
                            bufferedSamples.toFloat() / SAMPLE_RATE_HZ.toFloat(),
                            isFinal = true
                        )
                        currentLang = if (detected != null && detected.second >= minFinalProb && detected.first in installed) {
                            Log.i(TAG, "tinylid final pick '${detected.first}' (p=${detected.second})")
                            detected.first
                        } else {
                            Log.i(TAG, "tinylid unsure (${detected?.first}:${detected?.second}); keeping fallback '$initialLang'")
                            initialLang
                        }
                        notifyLang(currentLang)
                        sessionPtr = openSessionFor(currentLang)
                        if (sessionPtr != 0L) {
                            parser = TinyAsrEventParser()
                            for (bChunk in bufferedChunks) {
                                if (activeSessionId.get() != mySessionId || isCancelled.get()) break
                                val json = TinyAsrNative.sessionPushJson(sessionPtr, bChunk, bChunk.size)
                                parser.applyEvents(json)
                            }
                        }
                        bufferedChunks.clear()
                    }

                    if (sessionPtr != 0L) {
                        val finalJson = TinyAsrNative.sessionFinishJson(sessionPtr)
                        parser.applyEvents(finalJson)
                        val transcript = parser.finalText.trim()
                        val finalLang = currentLang
                        mainHandler.post {
                            if (activeSessionId.get() == mySessionId && !isCancelled.get()) {
                                isListening = false
                                onLanguageDetected?.invoke(finalLang)
                                listener.onFinalResult(transcript)
                            }
                        }
                    } else {
                        mainHandler.post {
                            if (activeSessionId.get() == mySessionId && !isCancelled.get()) {
                                isListening = false
                                listener.onFinalResult("")
                            }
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
                if (sessionPtr != 0L) {
                    TinyAsrNative.nativeSessionFree(sessionPtr)
                }
            }
        }
    }

    fun stopListening() {
        isListening = false
        isRecording.set(false)
    }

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
            freeNativeModels()
        }
    }

    fun destroy() {
        if (isDestroyed.getAndSet(true)) return
        cancelInternal(notifyStopped = false)
        workerExecutor.execute {
            freeNativeModels()
        }
        workerExecutor.shutdown()
    }

    private fun freeNativeModels() {
        val mPtr = modelsPtr
        if (mPtr != 0L) {
            modelsPtr = 0L
            loadedModelLang = null
            TinyAsrNative.nativeFree(mPtr)
            Log.i(TAG, "Released TinyASR native ASR model")
        }
        val lPtr = lidPtr
        if (lPtr != 0L) {
            lidPtr = 0L
            TinyAsrNative.nativeLidFree(lPtr)
            Log.i(TAG, "Released tinylid model")
        }
    }

    private fun ensureLidLoaded(fallbackLang: String) {
        if (lidPtr != 0L) return
        val lidFile = TinyAsrModelManager.getLidFile(context) ?: return
        val vadFile = TinyAsrModelManager.getModelPaths(context, fallbackLang)?.vadFile
        val threads = if (pinnedBigCores > 0) pinnedBigCores.coerceIn(1, 4) else 2
        val loaded = TinyAsrNative.nativeLidLoadFile(
            lidFile.absolutePath,
            vadFile?.absolutePath,
            threads
        )
        if (loaded == 0L) {
            Log.w(TAG, "Failed to load tinylid.bin: ${TinyAsrNative.lastError()}")
        } else {
            lidPtr = loaded
        }
    }

    private fun ensureModelLoaded(mySessionId: Long, langCode: String): Boolean {
        if (modelsPtr != 0L && loadedModelLang == langCode) return true

        // Keep only 1 ASR model in memory at a time (~120 MiB)
        if (modelsPtr != 0L) {
            val oldPtr = modelsPtr
            modelsPtr = 0L
            loadedModelLang = null
            TinyAsrNative.nativeFree(oldPtr)
        }

        val paths = TinyAsrModelManager.getModelPaths(context, langCode)
        if (paths == null || !TinyAsrModelManager.isLanguageReady(context, langCode)) {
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
            Log.e(TAG, "Corrupt or incompatible TinyASR model for '$langCode', removing: $err")
            TinyAsrModelManager.deleteLanguageModel(context, langCode)
            postError(mySessionId, context.getString(R.string.tinyasr_error_corrupt))
            return false
        }

        modelsPtr = loaded
        loadedModelLang = langCode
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

    private fun flattenChunks(chunks: List<FloatArray>, totalSamples: Int): FloatArray {
        val out = FloatArray(totalSamples)
        var offset = 0
        for (c in chunks) {
            val copyLen = minOf(c.size, totalSamples - offset)
            if (copyLen <= 0) break
            System.arraycopy(c, 0, out, offset, copyLen)
            offset += copyLen
        }
        return out
    }

    private fun formatPreview(langCode: String, text: String): String {
        val tag = langCode.uppercase()
        return "[$tag] $text"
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
        private const val MAX_RECORDING_MS = 60_000L
        private const val SPEECH_RMS_THRESHOLD = 0.015f
        private const val LID_CHECK_1_SAMPLES = SAMPLE_RATE_HZ * 3 / 2 // 1.5 s
        private const val LID_CHECK_2_SAMPLES = SAMPLE_RATE_HZ * 3     // 3.0 s
        private const val LID_CHECK_3_SAMPLES = SAMPLE_RATE_HZ * 6     // 6.0 s
        private const val MAX_LID_BUFFER_SAMPLES = SAMPLE_RATE_HZ * 20 // cap at 20 s
        private val END_OF_AUDIO = FloatArray(0)
    }
}

// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import android.view.inputmethod.InputConnection
import androidx.core.content.ContextCompat
import helium314.keyboard.latin.AudioAndHapticFeedbackManager
import helium314.keyboard.latin.LatinIME
import helium314.keyboard.latin.R
import helium314.keyboard.latin.settings.Defaults
import helium314.keyboard.latin.settings.Settings
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.getPlatformDialogThemeContext
import helium314.keyboard.latin.utils.prefs
import helium314.keyboard.latin.voice.tinyasr.TinyAsrModelManager
import helium314.keyboard.latin.voice.tinyasr.TinyAsrNative
import helium314.keyboard.latin.voice.tinyasr.TinyAsrSpeechRecognizer
import helium314.keyboard.event.HapticEvent
import helium314.keyboard.keyboard.internal.keyboard_parser.floris.KeyCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Controller for the Bengali Voice-to-Text and Real-Time Typing Translation feature.
 * Coordinates UI, SpeechRecognitionManager, TranslationService, and LatinIME text input.
 */
class VoiceTranslateManager(private val latinIME: LatinIME) : SpeechRecognitionManager.Callback {

    data class TranslationPair(
        val sourceCode: String,
        val sourceName: String,
        val targetCode: String,
        val targetName: String
    ) {
        val displayLabel: String get() = "$sourceName ➔ $targetName"
    }

    private val context: Context get() = latinIME
    private val prefs: SharedPreferences get() = latinIME.prefs()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(Dispatchers.Main + Job())

    private var barView: VoiceTranslateBarView? = null
    private var speechRecognizer: SpeechRecognitionManager? = null
    private var tinyAsrRecognizer: TinyAsrSpeechRecognizer? = null
    private var activeDownloadJob: Job? = null
    private var activeDownloadDialog: AlertDialog? = null
    private var debounceJob: Job? = null

    fun shouldUseTinyAsr(): Boolean {
        val selected = prefs.getString(Settings.PREF_VOICE_ENGINE, Defaults.PREF_VOICE_ENGINE)
        return selected != ENGINE_GOOGLE && TinyAsrNative.isLibraryLoaded
    }

    private fun isCurrentlyListening(): Boolean {
        return (tinyAsrRecognizer?.isListening == true) || (speechRecognizer?.isListening == true)
    }

    // Bounded LRU cache to prevent unbounded memory growth across long keyboard lifetimes
    val wordCache: MutableMap<String, String> = object : LinkedHashMap<String, String>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean {
            return size > MAX_WORD_CACHE_SIZE
        }
    }

    var isActive: Boolean = false
        private set

    private var cachedSourceText: String = ""
    private var cachedTranslatedText: String = ""
    private var lastTinyAsrDetectedLang: String? = null
    private var resetStatusRunnable: Runnable? = null
    private var suppressSelfChangeUntilMs: Long = 0L

    private fun suppressSelfChangeWindow(durationMs: Long = SELF_CHANGE_SUPPRESS_MS) {
        suppressSelfChangeUntilMs = SystemClock.elapsedRealtime() + durationMs
    }

    private fun isSelfChangeSuppressed(): Boolean {
        return SystemClock.elapsedRealtime() < suppressSelfChangeUntilMs
    }

    private var currentPairIndex: Int
        get() = prefs.getInt(PREF_TRANSLATE_PAIR_INDEX, 0).coerceIn(0, SUPPORTED_PAIRS.lastIndex)
        set(value) = prefs.edit().putInt(PREF_TRANSLATE_PAIR_INDEX, value).apply()

    val currentPair: TranslationPair
        get() = SUPPORTED_PAIRS[currentPairIndex]

    fun toggle() {
        if (isActive) {
            close()
        } else {
            open()
        }
    }

    /**
     * Entry point for the main toolbar/keyboard Mic button (KeyCode.VOICE_INPUT).
     * Opens the clean voice strip and immediately starts on-device TinyASR recognition
     * (or toggles listening off if already recording).
     */
    fun openAndStartVoice() {
        if (latinIME.isCurrentFieldPassword) return
        if (!isActive) {
            open()
        }
        toggleMic()
    }

    fun open() {
        if (latinIME.isCurrentFieldPassword) return
        isActive = true

        val view = barView ?: VoiceTranslateBarView(context).also { barView = it }
        view.applyThemeColors()
        applyCurrentLanguagePair()
        view.setListeningState(false)
        view.setTranslateButtonVisible(false)
        view.setStatusText(context.getString(R.string.voice_translate_status_tap_mic))

        view.onCloseClickListener = {
            provideFeedback(view)
            close()
        }

        view.onTargetToggleClickListener = {
            provideFeedback(view)
            toggleTargetLanguage()
        }

        view.onTargetToggleLongClickListener = {
            provideFeedback(view)
            showLanguagePickerDialog()
            true
        }

        view.onMicClickListener = {
            provideFeedback(view)
            toggleMic()
        }

        view.onTranslateTextClickListener = {
            translateAndReplaceCurrentText()
        }

        view.onStatusTranscriptClickListener = {
            if (cachedTranslatedText.isNotBlank()) {
                translateAndReplaceCurrentText()
            }
        }

        // Attach translation strip to SuggestionStripView
        latinIME.suggestionStripView?.setVoiceTranslateView(view)

        // Check if there is already typed text in editor to preview immediately
        onEditorTextChanged()
    }

    /**
     * Re-attaches the active translation strip if SuggestionStripView is recreated
     * due to orientation change, keyboard reload, or theme update.
     */
    fun onSuggestionStripRecreated() {
        if (!isActive) return
        if (latinIME.isCurrentFieldPassword) {
            close()
            return
        }
        val view = barView ?: return
        view.applyThemeColors()
        val pair = currentPair
        view.updateLanguagePair(pair.sourceName, pair.targetName)
        latinIME.suggestionStripView?.setVoiceTranslateView(view)
    }

    fun close() {
        isActive = false
        cancelResetStatusTimer()
        debounceJob?.cancel()
        activeDownloadJob?.cancel()
        activeDownloadJob = null
        try { activeDownloadDialog?.dismiss() } catch (_: Exception) {}
        activeDownloadDialog = null
        tinyAsrRecognizer?.cancel()
        tinyAsrRecognizer?.releaseModel()
        speechRecognizer?.stopListening()
        barView?.setListeningState(false)
        barView?.setTranslateButtonVisible(false)

        cachedSourceText = ""
        cachedTranslatedText = ""

        latinIME.suggestionStripView?.removeVoiceTranslateView()
        latinIME.setNeutralSuggestionStrip()
    }

    private fun applyCurrentLanguagePair() {
        val pair = currentPair
        barView?.updateLanguagePair(pair.sourceName, pair.targetName)
        // Refresh preview if text exists
        if (cachedSourceText.isNotBlank()) {
            onEditorTextChanged()
        }
    }

    private fun toggleTargetLanguage() {
        currentPairIndex = (currentPairIndex + 1) % SUPPORTED_PAIRS.size
        applyCurrentLanguagePair()
    }

    private fun showLanguagePickerDialog() {
        val windowToken = latinIME.window?.window?.attributes?.token
            ?: latinIME.suggestionStripView?.windowToken
            ?: return
        val items = SUPPORTED_PAIRS.map { it.displayLabel }.toTypedArray()
        val dialog = AlertDialog.Builder(getPlatformDialogThemeContext(latinIME))
            .setTitle(R.string.voice_translate_dialog_title)
            .setSingleChoiceItems(items, currentPairIndex) { di, which ->
                di.dismiss()
                currentPairIndex = which
                applyCurrentLanguagePair()
            }
            .create()

        val window = dialog.window
        val layoutParams = window?.attributes
        layoutParams?.token = windowToken
        layoutParams?.type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG
        window?.attributes = layoutParams
        window?.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        dialog.show()
    }

    private fun toggleMic() {
        if (tinyAsrRecognizer?.isListening == true) {
            // Stop capture and run final second-pass decode; onFinalResult will commit & update status
            tinyAsrRecognizer?.stopListening()
            barView?.setListeningState(false)
            barView?.setStatusText(context.getString(R.string.voice_translate_status_processing))
        } else if (speechRecognizer?.isListening == true) {
            speechRecognizer?.stopListening()
            barView?.setListeningState(false)
            barView?.setStatusText(context.getString(R.string.voice_translate_status_tap_mic))
        } else if (activeDownloadJob?.isActive == true) {
            activeDownloadJob?.cancel()
            activeDownloadJob = null
            barView?.setStatusText(context.getString(R.string.voice_translate_status_tap_mic))
        } else {
            if (hasRecordAudioPermission()) {
                startListening()
            } else {
                requestMicrophonePermission()
            }
        }
    }

    private fun startListening(forceGoogleFallback: Boolean = false) {
        cancelResetStatusTimer()
        debounceJob?.cancel()

        if (!forceGoogleFallback && shouldUseTinyAsr()) {
            val preferredLang = prefs.getString(Settings.PREF_TINYASR_VOICE_LANG, Defaults.PREF_TINYASR_VOICE_LANG) ?: "auto"
            val targetPack = if (preferredLang == "auto") TinyAsrModelManager.CODE_BN else preferredLang
            val isReady = if (preferredLang == "auto") {
                TinyAsrModelManager.isModelReady(context)
            } else {
                TinyAsrModelManager.isLanguageReady(context, preferredLang)
            }
            if (!isReady) {
                promptTinyAsrModelDownload(targetPack)
                return
            }
            speechRecognizer?.stopListening()
            val recognizer = tinyAsrRecognizer ?: TinyAsrSpeechRecognizer(context, this).also {
                tinyAsrRecognizer = it
            }
            lastTinyAsrDetectedLang = null
            recognizer.onLanguageDetected = { lang ->
                lastTinyAsrDetectedLang = lang
            }
            barView?.setListeningState(true)
            barView?.setStatusText(context.getString(R.string.voice_translate_status_listening))
            recognizer.startListening(preferredLang)
            return
        }

        lastTinyAsrDetectedLang = null
        tinyAsrRecognizer?.cancel()
        if (speechRecognizer == null) {
            speechRecognizer = SpeechRecognitionManager(context, this)
        }
        barView?.setListeningState(true)
        barView?.setStatusText(context.getString(R.string.voice_translate_status_listening))
        speechRecognizer?.startListening(currentPair.sourceCode)
    }

    private fun promptTinyAsrModelDownload(langCode: String = TinyAsrModelManager.CODE_BN) {
        val windowToken = latinIME.window?.window?.attributes?.token
            ?: latinIME.suggestionStripView?.windowToken
        if (windowToken == null) {
            startTinyAsrDownload(langCode)
            return
        }
        try { activeDownloadDialog?.dismiss() } catch (_: Exception) {}
        val packLabel = TinyAsrModelManager.LANGUAGE_PACKS[langCode]?.displayLabel ?: "Bengali"
        val dialogMsg = if (langCode == TinyAsrModelManager.CODE_BN) {
            context.getString(R.string.tinyasr_download_dialog_msg)
        } else {
            "Download Telegram's TinyASR $packLabel on-device speech model once for fast, private, offline voice typing."
        }
        val dialog = AlertDialog.Builder(getPlatformDialogThemeContext(latinIME))
            .setTitle(R.string.tinyasr_download_dialog_title)
            .setMessage(dialogMsg)
            .setPositiveButton(R.string.tinyasr_download_button) { di, _ ->
                di.dismiss()
                startTinyAsrDownload(langCode)
            }
            .setNeutralButton(R.string.tinyasr_use_google_button) { di, _ ->
                di.dismiss()
                startListening(forceGoogleFallback = true)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()

        val window = dialog.window
        val layoutParams = window?.attributes
        layoutParams?.token = windowToken
        layoutParams?.type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG
        window?.attributes = layoutParams
        window?.addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
        activeDownloadDialog = dialog
        dialog.show()
    }

    private fun startTinyAsrDownload(langCode: String = TinyAsrModelManager.CODE_BN) {
        if (activeDownloadJob?.isActive == true) return
        barView?.setListeningState(false)
        barView?.setStatusText(context.getString(R.string.tinyasr_downloading_status, "TinyASR", 0))

        activeDownloadJob = scope.launch {
            val result = TinyAsrModelManager.downloadLanguagePack(context, langCode, includeLid = true) { progress ->
                if (isActive) {
                    barView?.setStatusText(
                        context.getString(R.string.tinyasr_downloading_status, progress.stageLabel, progress.percent)
                    )
                }
            }
            activeDownloadJob = null
            if (!isActive) return@launch

            result.onSuccess {
                barView?.setStatusText(context.getString(R.string.tinyasr_download_complete))
                if (hasRecordAudioPermission()) {
                    startListening()
                }
            }.onFailure { err ->
                if (err !is CancellationException) {
                    Log.e(TAG, "Inline TinyASR model download failed", err)
                    barView?.setStatusText(
                        context.getString(R.string.tinyasr_download_failed, err.localizedMessage ?: "network error")
                    )
                    scheduleResetStatus(3500)
                }
            }
        }
    }

    private fun requestMicrophonePermission() {
        VoicePermissionActivity.onPermissionResult = { isGranted ->
            if (isGranted && isActive) {
                startListening()
            } else if (isActive) {
                barView?.setStatusText(context.getString(R.string.voice_translate_permission_required))
            }
        }
        val intent = Intent(context, VoicePermissionActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    private fun hasRecordAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    // --- Typing Translation (Type-to-Translate) ---

    fun onEditorTextChanged() {
        if (!isActive) return
        if (latinIME.isCurrentFieldPassword) {
            close()
            return
        }
        if (isSelfChangeSuppressed()) return
        if (isCurrentlyListening()) return

        debounceJob?.cancel()
        val ic = latinIME.currentInputConnection ?: return
        val currentText = getRelevantText(ic)

        if (currentText.isBlank()) {
            barView?.setTranslateButtonVisible(false)
            cachedSourceText = ""
            cachedTranslatedText = ""
            if (!isCurrentlyListening() && activeDownloadJob?.isActive != true) {
                barView?.setStatusText(context.getString(R.string.voice_translate_status_tap_mic))
            }
            return
        }

        barView?.setTranslateButtonVisible(true)
        cachedSourceText = currentText

        // Debounce live translation preview by 300ms
        debounceJob = scope.launch {
            delay(300)
            if (!isActive || latinIME.isCurrentFieldPassword) return@launch
            val effectiveSource = resolveSourceLang(currentText, currentPair.sourceCode)
            val result = TranslationService.translate(
                text = currentText,
                sourceLang = effectiveSource,
                targetLang = currentPair.targetCode
            )
            if (!isActive || latinIME.isCurrentFieldPassword) return@launch
            result.fold(
                onSuccess = { translated ->
                    if (translated.isNotBlank()) {
                        cachedTranslatedText = translated
                        barView?.setStatusText("➔ $translated")
                    }
                },
                onFailure = {
                    // Silently fail for live preview so normal typing is not disturbed
                }
            )
        }
    }

    fun translateAndReplaceCurrentText() {
        if (!isActive || latinIME.isCurrentFieldPassword) return
        val ic = latinIME.currentInputConnection ?: return
        debounceJob?.cancel()

        val textToTranslate = getRelevantText(ic)
        if (textToTranslate.isBlank()) return

        barView?.let { provideFeedback(it) }

        // If translation preview is already ready:
        if (cachedTranslatedText.isNotBlank() && cachedSourceText == textToTranslate) {
            applyTranslationToInputConnection(ic, textToTranslate, cachedTranslatedText)
            return
        }

        // Otherwise fetch translation immediately and commit
        barView?.setStatusText(context.getString(R.string.voice_translate_status_translating))
        scope.launch {
            val effectiveSource = resolveSourceLang(textToTranslate, currentPair.sourceCode)
            val result = TranslationService.translate(
                text = textToTranslate,
                sourceLang = effectiveSource,
                targetLang = currentPair.targetCode
            )
            if (!isActive || latinIME.isCurrentFieldPassword) return@launch
            val freshIc = latinIME.currentInputConnection ?: return@launch
            result.fold(
                onSuccess = { translated ->
                    if (translated.isNotBlank()) {
                        applyTranslationToInputConnection(freshIc, textToTranslate, translated)
                    } else {
                        barView?.setStatusText(context.getString(R.string.voice_translate_error_translation))
                        scheduleResetStatus(2000)
                    }
                },
                onFailure = { error ->
                    Log.e(TAG, "Typing translation error", error)
                    barView?.setStatusText(context.getString(R.string.voice_translate_error_translation))
                    scheduleResetStatus(2500)
                }
            )
        }
    }

    private fun applyTranslationToInputConnection(
        ic: InputConnection,
        originalText: String,
        translatedText: String
    ) {
        suppressSelfChangeWindow()
        val selected = ic.getSelectedText(0)?.toString()
        if (!selected.isNullOrBlank()) {
            ic.commitText(translatedText, 1)
        } else {
            val before = ic.getTextBeforeCursor(1000, 0)?.toString() ?: ""
            val deleteLength = if (before.endsWith(originalText)) {
                originalText.length
            } else if (before.trimEnd().endsWith(originalText)) {
                before.length - before.trimEnd().length + originalText.length
            } else {
                before.length
            }
            if (deleteLength > 0) {
                ic.deleteSurroundingText(deleteLength, 0)
            }
            ic.commitText(translatedText, 1)
        }
        cachedSourceText = ""
        cachedTranslatedText = ""
        barView?.setTranslateButtonVisible(false)
        barView?.setStatusText(context.getString(R.string.voice_translate_status_translated))
        scheduleResetStatus(2500)
    }

    fun onSpacePressed() {
        if (!isActive) return
        if (latinIME.isCurrentFieldPassword) {
            close()
            return
        }
        val ic = latinIME.currentInputConnection ?: return
        val textBefore = ic.getTextBeforeCursor(200, 0)?.toString() ?: ""
        if (!textBefore.endsWith(" ")) return

        val lastWord = textBefore.trimEnd().substringAfterLast(' ').substringAfterLast('\n').trim()
        if (lastWord.isEmpty()) return

        val pair = currentPair
        val shouldConvert = when (pair.targetCode) {
            "benglish" -> lastWord.any { it in '\u0980'..'\u09FF' }
            "bn" -> lastWord.any { it in 'a'..'z' || it in 'A'..'Z' }
            else -> false
        }
        if (!shouldConvert) return

        // 1. Check in-memory word cache first
        val cached = wordCache[lastWord]
        if (cached != null) {
            if (cached.isNotBlank() && cached != lastWord) {
                replaceWordInInputConnection(ic, lastWord, cached)
            }
            return
        }

        // 2. Check if live preview already translated this word
        if (cachedTranslatedText.isNotBlank() && cachedSourceText == lastWord) {
            val converted = cachedTranslatedText
            wordCache[lastWord] = converted
            if (converted != lastWord) {
                replaceWordInInputConnection(ic, lastWord, converted)
            }
            return
        }

        // 3. Fetch transliteration / romanization asynchronously
        scope.launch {
            val result = if (pair.targetCode == "benglish") {
                TranslationService.romanizeBengali(lastWord)
            } else {
                TranslationService.transliterateBenglish(lastWord)
            }

            result.fold(
                onSuccess = { convertedWord ->
                    if (convertedWord.isNotBlank()) {
                        wordCache[lastWord] = convertedWord
                        if (convertedWord != lastWord && isActive && !latinIME.isCurrentFieldPassword) {
                            val freshIc = latinIME.currentInputConnection ?: return@fold
                            replaceWordInInputConnection(freshIc, lastWord, convertedWord)
                        }
                    }
                },
                onFailure = { error ->
                    Log.e(TAG, "Auto-convert on space error for '$lastWord'", error)
                }
            )
        }
    }

    fun replaceWordInInputConnection(
        ic: InputConnection,
        lastWord: String,
        convertedWord: String
    ): Boolean {
        suppressSelfChangeWindow()
        val replaced = replaceWord(ic, lastWord, convertedWord)
        if (replaced) {
            cachedSourceText = ""
            cachedTranslatedText = ""
            barView?.setTranslateButtonVisible(false)
            barView?.setStatusText("➔ $convertedWord")
            scheduleResetStatus(2000)
        }
        return replaced
    }

    private fun getRelevantText(ic: InputConnection): String {
        val selected = ic.getSelectedText(0)?.toString()
        if (!selected.isNullOrBlank()) {
            return selected.trim()
        }
        val before = ic.getTextBeforeCursor(500, 0)?.toString() ?: ""
        return before.trim()
    }

    private fun resolveSourceLang(text: String, defaultSource: String): String {
        return when {
            defaultSource == "benglish" -> "benglish"
            text.any { it in '\u0980'..'\u09FF' } -> "bn" // Bengali script
            text.any { it in '\u0900'..'\u097F' } -> "hi" // Devanagari (Hindi) script
            text.all { it.isWhitespace() || it.code in 0x00..0x7F } && defaultSource != "en" -> "auto"
            else -> defaultSource
        }
    }

    // --- SpeechRecognitionManager.Callback implementations ---

    override fun onReady() {
        barView?.setListeningState(true)
        barView?.setStatusText(context.getString(R.string.voice_translate_status_listening))
    }

    override fun onBeginningOfSpeech() {
        barView?.setListeningState(true)
        barView?.setStatusText(context.getString(R.string.voice_translate_status_listening))
    }

    override fun onRmsChanged(rmsdB: Float) {}

    override fun onPartialResult(partialText: String) {
        if (partialText.isNotBlank()) {
            barView?.setStatusText(partialText)
        }
    }

    override fun onFinalResult(finalText: String) {
        barView?.setListeningState(false)
        if (finalText.isBlank()) {
            barView?.setStatusText(context.getString(R.string.voice_translate_error_no_match))
            scheduleResetStatus(3000)
            return
        }

        barView?.setStatusText(context.getString(R.string.voice_translate_status_translating))
        translateAndCommitSpeech(finalText)
    }

    override fun onError(errorCode: Int, userFriendlyMessage: String) {
        barView?.setListeningState(false)
        barView?.setStatusText(userFriendlyMessage)
        scheduleResetStatus(3500)
    }

    override fun onStopped() {
        barView?.setListeningState(false)
    }

    private fun commitSpeechText(text: String) {
        suppressSelfChangeWindow()
        latinIME.onTextInput(text)
    }

    private fun translateAndCommitSpeech(speechText: String) {
        // When TinyASR detected non-Bengali speech (e.g. English or Hindi), commit it directly verbatim
        val detected = lastTinyAsrDetectedLang
        lastTinyAsrDetectedLang = null
        if (detected != null && detected != TinyAsrModelManager.CODE_BN) {
            barView?.setStatusText("✓ [${detected.uppercase()}] $speechText")
            commitSpeechText(speechText)
            scheduleResetStatus(3000)
            return
        }

        val pair = currentPair
        if (pair.targetCode == "benglish") {
            scope.launch {
                val romanizeResult = TranslationService.romanizeBengali(speechText)
                romanizeResult.fold(
                    onSuccess = { benglishText ->
                        val textToCommit = if (benglishText.isNotBlank()) benglishText else speechText
                        barView?.setStatusText("✓ $textToCommit")
                        commitSpeechText(textToCommit)
                        scheduleResetStatus(3000)
                    },
                    onFailure = { error ->
                        Log.e(TAG, "Speech romanize error", error)
                        barView?.setStatusText("✓ $speechText")
                        commitSpeechText(speechText)
                        scheduleResetStatus(3000)
                    }
                )
            }
            return
        }

        if (pair.targetCode == "bn") {
            val hasBengali = speechText.any { it in '\u0980'..'\u09FF' }
            val hasLatin = speechText.any { it in 'a'..'z' || it in 'A'..'Z' }

            // If speech contains Bengali script, do NOT translate — commit directly to active field!
            if (hasBengali && !hasLatin) {
                barView?.setStatusText("✓ $speechText")
                commitSpeechText(speechText)
                scheduleResetStatus(3000)
                return
            }

            // If speech contains Latin characters (Benglish / Banglish), transliterate to Bengali script!
            if (hasLatin) {
                scope.launch {
                    val transliterateResult = TranslationService.transliterateBenglish(speechText)
                    transliterateResult.fold(
                        onSuccess = { bengaliText ->
                            val textToCommit = if (bengaliText.isNotBlank()) bengaliText else speechText
                            barView?.setStatusText("✓ $textToCommit")
                            commitSpeechText(textToCommit)
                            scheduleResetStatus(3000)
                        },
                        onFailure = { error ->
                            Log.e(TAG, "Speech Benglish transliteration error", error)
                            val fallback = TranslationService.translate(speechText, "benglish", "bn")
                            val fallbackText = fallback.getOrNull()?.takeIf { it.isNotBlank() } ?: speechText
                            barView?.setStatusText("✓ $fallbackText")
                            commitSpeechText(fallbackText)
                            scheduleResetStatus(3000)
                        }
                    )
                }
                return
            }

            // Neither Bengali nor Latin (e.g. numbers, emojis, punctuation)
            barView?.setStatusText("✓ $speechText")
            commitSpeechText(speechText)
            scheduleResetStatus(3000)
            return
        }

        // Translation for other target languages (e.g. bn -> en, bn -> hi, etc.)
        val effectiveSource = resolveSourceLang(speechText, pair.sourceCode)
        scope.launch {
            val result = TranslationService.translate(
                text = speechText,
                sourceLang = effectiveSource,
                targetLang = pair.targetCode
            )

            result.fold(
                onSuccess = { translatedText ->
                    if (translatedText.isNotBlank()) {
                        commitSpeechText(translatedText)
                        barView?.setStatusText("✓ $translatedText")
                        scheduleResetStatus(3000)
                    } else {
                        barView?.setStatusText(speechText)
                        commitSpeechText(speechText)
                        scheduleResetStatus(3000)
                    }
                },
                onFailure = { error ->
                    Log.e(TAG, "Speech translation error", error)
                    barView?.setStatusText(context.getString(R.string.voice_translate_error_translation))
                    commitSpeechText(speechText)
                    scheduleResetStatus(3500)
                }
            )
        }
    }

    private fun scheduleResetStatus(delayMillis: Long) {
        cancelResetStatusTimer()
        val runnable = Runnable {
            if (isActive && !isCurrentlyListening() && activeDownloadJob?.isActive != true && barView != null) {
                barView?.setStatusText(context.getString(R.string.voice_translate_status_tap_mic))
            }
        }
        resetStatusRunnable = runnable
        mainHandler.postDelayed(runnable, delayMillis)
    }

    private fun cancelResetStatusTimer() {
        resetStatusRunnable?.let { mainHandler.removeCallbacks(it) }
        resetStatusRunnable = null
    }

    private fun provideFeedback(view: android.view.View) {
        AudioAndHapticFeedbackManager.getInstance().performHapticAndAudioFeedback(
            KeyCode.NOT_SPECIFIED,
            view,
            HapticEvent.KEY_PRESS
        )
    }

    fun onInputViewFinished() {
        cancelResetStatusTimer()
        debounceJob?.cancel()
        try { activeDownloadDialog?.dismiss() } catch (_: Exception) {}
        activeDownloadDialog = null
        tinyAsrRecognizer?.cancel()
        speechRecognizer?.stopListening()
        barView?.setListeningState(false)
    }

    fun onDestroy() {
        cancelResetStatusTimer()
        debounceJob?.cancel()
        activeDownloadJob?.cancel()
        activeDownloadJob = null
        VoicePermissionActivity.onPermissionResult = null
        try { activeDownloadDialog?.dismiss() } catch (_: Exception) {}
        activeDownloadDialog = null
        tinyAsrRecognizer?.destroy()
        tinyAsrRecognizer = null
        speechRecognizer?.destroy()
        speechRecognizer = null
        barView = null
        wordCache.clear()
        scope.cancel()
    }

    companion object {
        private const val TAG = "VoiceTranslateManager"
        private const val MAX_WORD_CACHE_SIZE = 500
        private const val SELF_CHANGE_SUPPRESS_MS = 300L
        const val PREF_TRANSLATE_PAIR_INDEX = "pref_translate_pair_index"
        const val ENGINE_TINYASR = "tinyasr"
        const val ENGINE_GOOGLE = "google"

        val SUPPORTED_PAIRS = listOf(
            TranslationPair("bn", "বাংলা", "benglish", "Benglish"),
            TranslationPair("benglish", "Benglish", "bn", "বাংলা")
        )

        fun replaceWord(
            ic: InputConnection,
            lastWord: String,
            convertedWord: String
        ): Boolean {
            val currentBefore = ic.getTextBeforeCursor(200, 0)?.toString() ?: ""
            val targetPattern = "$lastWord "
            val patternIndex = currentBefore.lastIndexOf(targetPattern)
            if (patternIndex != -1) {
                val charsAfterPattern = currentBefore.length - (patternIndex + targetPattern.length)
                val totalDeleteLength = targetPattern.length + charsAfterPattern
                val textToRecommit = "$convertedWord " + currentBefore.substring(patternIndex + targetPattern.length)
                ic.deleteSurroundingText(totalDeleteLength, 0)
                ic.commitText(textToRecommit, 1)
                return true
            }
            return false
        }
    }
}

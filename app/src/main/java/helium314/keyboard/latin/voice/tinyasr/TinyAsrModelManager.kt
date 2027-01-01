// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice.tinyasr

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import helium314.keyboard.latin.utils.Log
import helium314.keyboard.latin.utils.prefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import kotlin.coroutines.coroutineContext

/**
 * Downloads, validates, unpacks, and tracks Telegram's TinyASR on-device models:
 * - Language packs: Bengali (`bn`), English (`en`), Hindi (`hi`)
 * - Shared helpers: `silero-vad`, `tinypar` (optional formatter), `tinylid` (auto language detection)
 *
 * Follows INTEGRATION.md version resolution rules: for each code, selects the entry with
 * the highest `version <= tinyasr_version()`.
 */
object TinyAsrModelManager {
    private const val TAG = "TinyAsrModelMgr"

    const val MODELS_JSON_URL = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models.json"
    const val DEFAULT_BN_URL = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/bn.tzf.gz"
    const val DEFAULT_EN_URL = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/en-ru-uk.tzf.gz"
    const val DEFAULT_HI_URL = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/hi-mr-ur.tzf.gz"
    const val DEFAULT_VAD_URL = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/silero_vad.onnx.gz"
    const val DEFAULT_PARA_URL = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/tinypar.tpar.gz"
    const val DEFAULT_LID_URL = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/tinylid.bin.gz"
    const val DEFAULT_MODEL_VERSION = 10

    const val CODE_BN = "bn"
    const val CODE_EN = "en"
    const val CODE_HI = "hi"
    const val CODE_VAD = "silero-vad"
    const val CODE_PARA = "tinypar"
    const val CODE_LID = "tinylid"

    const val APPROX_TOTAL_DOWNLOAD_BYTES = 38_480_000L
    private const val MIN_REQUIRED_FREE_BYTES = 120L * 1024L * 1024L
    private val downloadMutex = Mutex()

    private const val DIR_NAME = "tinyasr"
    private const val FILE_BN = "bn.tzf"
    private const val FILE_EN = "en-ru-uk.tzf"
    private const val FILE_HI = "hi-mr-ur.tzf"
    private const val FILE_VAD = "silero_vad.onnx"
    private const val FILE_PARA = "tinypar.tpar"
    private const val FILE_LID = "tinylid.bin"

    private const val PREF_VER_PREFIX = "tinyasr_ver_"
    private const val PREF_URL_PREFIX = "tinyasr_url_"
    // Legacy v4.4.0 keys preserved for seamless in-place upgrades
    private const val LEGACY_PREF_BN_VERSION = "tinyasr_bn_version"
    private const val LEGACY_PREF_BN_URL = "tinyasr_bn_url"
    private const val LEGACY_PREF_VAD_VERSION = "tinyasr_vad_version"
    private const val LEGACY_PREF_VAD_URL = "tinyasr_vad_url"
    private const val LEGACY_PREF_PARA_VERSION = "tinyasr_para_version"
    private const val LEGACY_PREF_PARA_URL = "tinyasr_para_url"

    val SUPPORTED_LANGUAGES = listOf(CODE_BN, CODE_EN, CODE_HI)

    data class LanguagePackInfo(
        val code: String,
        val fileName: String,
        val displayLabel: String,
        val defaultUrl: String,
        val estimatedBytes: Long
    )

    val LANGUAGE_PACKS = mapOf(
        CODE_BN to LanguagePackInfo(CODE_BN, FILE_BN, "Bengali", DEFAULT_BN_URL, 35_825_000L),
        CODE_EN to LanguagePackInfo(CODE_EN, FILE_EN, "English", DEFAULT_EN_URL, 33_400_000L),
        CODE_HI to LanguagePackInfo(CODE_HI, FILE_HI, "Hindi", DEFAULT_HI_URL, 31_850_000L)
    )

    data class ModelEntry(
        val code: String,
        val url: String,
        val version: Int
    )

    data class ModelPaths(
        val asrFile: File,
        val vadFile: File,
        val paraFile: File?,
        val lidFile: File? = null
    )

    data class DownloadProgress(
        val stageLabel: String,
        val percent: Int,
        val bytesRead: Long,
        val totalBytes: Long
    )

    fun modelsDir(context: Context): File = File(context.filesDir, DIR_NAME)

    private fun savedVersion(prefs: SharedPreferences, code: String): Int {
        val current = prefs.getInt(PREF_VER_PREFIX + code, 0)
        if (current > 0) return current
        return when (code) {
            CODE_BN -> prefs.getInt(LEGACY_PREF_BN_VERSION, 0)
            CODE_VAD -> prefs.getInt(LEGACY_PREF_VAD_VERSION, 0)
            CODE_PARA -> prefs.getInt(LEGACY_PREF_PARA_VERSION, 0)
            else -> 0
        }
    }

    private fun savedUrl(prefs: SharedPreferences, code: String): String? {
        val current = prefs.getString(PREF_URL_PREFIX + code, null)
        if (!current.isNullOrBlank()) return current
        return when (code) {
            CODE_BN -> prefs.getString(LEGACY_PREF_BN_URL, null)
            CODE_VAD -> prefs.getString(LEGACY_PREF_VAD_URL, null)
            CODE_PARA -> prefs.getString(LEGACY_PREF_PARA_URL, null)
            else -> null
        }
    }

    fun getLanguageModelFile(context: Context, langCode: String): File? {
        val pack = LANGUAGE_PACKS[normalizeCode(langCode)] ?: return null
        val file = File(modelsDir(context), pack.fileName)
        return file.takeIf { it.isFile && it.length() > 0L }
    }

    fun getLidFile(context: Context, maxVersion: Int = TinyAsrNative.versionOrDefault()): File? {
        val file = File(modelsDir(context), FILE_LID)
        if (!file.isFile || file.length() == 0L) return null
        val ver = savedVersion(context.prefs(), CODE_LID)
        return file.takeIf { ver in 1..maxVersion }
    }

    fun isLidReady(context: Context, maxVersion: Int = TinyAsrNative.versionOrDefault()): Boolean {
        return getLidFile(context, maxVersion) != null
    }

    fun getModelPaths(context: Context, langCode: String = CODE_BN): ModelPaths? {
        val dir = modelsDir(context)
        val asr = getLanguageModelFile(context, langCode) ?: return null
        val vad = File(dir, FILE_VAD)
        if (!vad.isFile || vad.length() == 0L) return null
        val para = File(dir, FILE_PARA).takeIf { it.isFile && it.length() > 0L }
        val lid = File(dir, FILE_LID).takeIf { it.isFile && it.length() > 0L }
        return ModelPaths(asrFile = asr, vadFile = vad, paraFile = para, lidFile = lid)
    }

    fun isLanguageReady(
        context: Context,
        langCode: String,
        maxVersion: Int = TinyAsrNative.versionOrDefault()
    ): Boolean {
        val normalized = normalizeCode(langCode)
        getModelPaths(context, normalized) ?: return false
        val prefs = context.prefs()
        val langVer = savedVersion(prefs, normalized)
        val vadVer = savedVersion(prefs, CODE_VAD)
        if (langVer <= 0 || vadVer <= 0) return false
        return langVer <= maxVersion && vadVer <= maxVersion
    }

    fun getInstalledLanguages(
        context: Context,
        maxVersion: Int = TinyAsrNative.versionOrDefault()
    ): List<String> {
        return SUPPORTED_LANGUAGES.filter { isLanguageReady(context, it, maxVersion) }
    }

    fun isModelReady(context: Context, maxVersion: Int = TinyAsrNative.versionOrDefault()): Boolean {
        return getInstalledLanguages(context, maxVersion).isNotEmpty()
    }

    fun getLanguageFileSizeBytes(context: Context, langCode: String): Long {
        return getLanguageModelFile(context, langCode)?.length() ?: 0L
    }

    fun getTotalInstalledSizeBytes(context: Context): Long {
        val dir = modelsDir(context)
        if (!dir.isDirectory) return 0L
        return dir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".tmp") && !it.name.endsWith(".gz") }
            ?.sumOf { it.length() } ?: 0L
    }

    fun deleteLanguageModel(context: Context, langCode: String) {
        val normalized = normalizeCode(langCode)
        val pack = LANGUAGE_PACKS[normalized] ?: return
        File(modelsDir(context), pack.fileName).delete()
        context.prefs().edit {
            remove(PREF_VER_PREFIX + normalized)
            remove(PREF_URL_PREFIX + normalized)
            if (normalized == CODE_BN) {
                remove(LEGACY_PREF_BN_VERSION)
                remove(LEGACY_PREF_BN_URL)
            }
        }
        // Clean up shared helpers if no language pack remains
        if (getInstalledLanguages(context, Int.MAX_VALUE).isEmpty()) {
            deleteModels(context)
        }
    }

    fun deleteModels(context: Context) {
        val dir = modelsDir(context)
        if (dir.exists()) {
            dir.listFiles()?.forEach { it.delete() }
        }
        context.prefs().edit {
            for (code in SUPPORTED_LANGUAGES + listOf(CODE_VAD, CODE_PARA, CODE_LID)) {
                remove(PREF_VER_PREFIX + code)
                remove(PREF_URL_PREFIX + code)
            }
            remove(LEGACY_PREF_BN_VERSION)
            remove(LEGACY_PREF_BN_URL)
            remove(LEGACY_PREF_VAD_VERSION)
            remove(LEGACY_PREF_VAD_URL)
            remove(LEGACY_PREF_PARA_VERSION)
            remove(LEGACY_PREF_PARA_URL)
        }
    }

    /**
     * Pure version resolution algorithm per Telegram TinyASR INTEGRATION.md:
     * For each code (case-insensitive, `_` treated equal to `-`), pick the entry
     * with the highest `version <= maxVersion`. For ties, the first entry wins.
     */
    fun resolveModelsJson(jsonString: String, maxVersion: Int): Map<String, ModelEntry> {
        val array = JSONArray(jsonString.trim())
        val best = LinkedHashMap<String, ModelEntry>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val version = obj.optInt("version", Int.MAX_VALUE)
            if (version > maxVersion) continue
            val url = obj.optString("model", "").trim()
            if (url.isEmpty()) continue
            val langs = obj.optJSONArray("languages") ?: continue
            for (j in 0 until langs.length()) {
                val rawCode = langs.optString(j, "").trim()
                if (rawCode.isEmpty()) continue
                val normalized = normalizeCode(rawCode)
                val existing = best[normalized]
                if (existing == null || version > existing.version) {
                    best[normalized] = ModelEntry(normalized, url, version)
                }
            }
        }
        return best
    }

    /**
     * Confidence threshold for switching/accepting a tinylid decision based on speech duration.
     * Matches Telegram TinyASR INTEGRATION.md recommendations.
     */
    fun minLidProbabilityForDuration(speechSeconds: Float, isFinal: Boolean): Float {
        if (isFinal) return 0.40f
        return when {
            speechSeconds >= 5.0f -> 0.60f
            speechSeconds >= 2.0f -> 0.75f
            else -> 0.85f
        }
    }

    private fun normalizeCode(code: String): String = code.lowercase().replace('_', '-')

    private fun defaultEntries(): Map<String, ModelEntry> = mapOf(
        CODE_BN to ModelEntry(CODE_BN, DEFAULT_BN_URL, DEFAULT_MODEL_VERSION),
        CODE_EN to ModelEntry(CODE_EN, DEFAULT_EN_URL, DEFAULT_MODEL_VERSION),
        CODE_HI to ModelEntry(CODE_HI, DEFAULT_HI_URL, DEFAULT_MODEL_VERSION),
        CODE_VAD to ModelEntry(CODE_VAD, DEFAULT_VAD_URL, DEFAULT_MODEL_VERSION),
        CODE_PARA to ModelEntry(CODE_PARA, DEFAULT_PARA_URL, DEFAULT_MODEL_VERSION),
        CODE_LID to ModelEntry(CODE_LID, DEFAULT_LID_URL, DEFAULT_MODEL_VERSION)
    )

    private fun fetchResolvedEntries(maxVersion: Int): Map<String, ModelEntry> {
        var connection: HttpURLConnection? = null
        return try {
            connection = openConnectionWithRedirects(MODELS_JSON_URL, timeoutMs = 12_000)
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                Log.w(TAG, "models.json HTTP ${connection.responseCode}; using defaults")
                return defaultEntries()
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val resolved = resolveModelsJson(body, maxVersion)
            val fallback = defaultEntries()
            buildMap {
                for (code in fallback.keys) {
                    put(code, resolved[code] ?: fallback.getValue(code))
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not fetch models.json; using defaults", e)
            defaultEntries()
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * Downloads Bengali (`bn`) + shared helpers (`silero-vad`, `tinypar`, `tinylid`).
     */
    suspend fun downloadModels(
        context: Context,
        maxVersion: Int = TinyAsrNative.versionOrDefault(),
        onProgress: (DownloadProgress) -> Unit
    ): Result<ModelPaths> = downloadLanguagePack(context, CODE_BN, includeLid = true, maxVersion, onProgress)

    /**
     * Downloads a specific language pack (`bn`, `en`, or `hi`) along with any missing shared helpers.
     * Automatically fetches `tinylid` when `includeLid` is true so auto language detection works seamlessly.
     */
    suspend fun downloadLanguagePack(
        context: Context,
        langCode: String,
        includeLid: Boolean = true,
        maxVersion: Int = TinyAsrNative.versionOrDefault(),
        onProgress: (DownloadProgress) -> Unit
    ): Result<ModelPaths> = withContext(Dispatchers.IO) {
        val normalized = normalizeCode(langCode)
        val pack = LANGUAGE_PACKS[normalized]
            ?: return@withContext Result.failure(IllegalArgumentException("Unsupported TinyASR language: $langCode"))

        if (!downloadMutex.tryLock()) {
            return@withContext Result.failure(IOException("TinyASR download is already in progress"))
        }
        try {
            val dir = modelsDir(context)
            if (!dir.exists() && !dir.mkdirs()) {
                return@withContext Result.failure(IOException("Could not create TinyASR directory"))
            }

            val usableBytes = dir.usableSpace
            if (usableBytes in 1L until MIN_REQUIRED_FREE_BYTES) {
                return@withContext Result.failure(
                    IOException("Not enough free storage (need at least 120 MB free)")
                )
            }

            withContext(Dispatchers.Main) {
                onProgress(DownloadProgress("Preparing…", 0, 0L, pack.estimatedBytes))
            }

            val entries = fetchResolvedEntries(maxVersion)
            val prefs = context.prefs()

            val tasks = mutableListOf(
                DownloadTask(CODE_VAD, "VAD", entries.getValue(CODE_VAD), File(dir, FILE_VAD), required = true, estimatedBytes = 1_940_000L),
                DownloadTask(CODE_PARA, "Formatter", entries.getValue(CODE_PARA), File(dir, FILE_PARA), required = false, estimatedBytes = 715_000L)
            )
            if (includeLid) {
                tasks.add(
                    DownloadTask(CODE_LID, "Language Detector", entries.getValue(CODE_LID), File(dir, FILE_LID), required = false, estimatedBytes = 3_880_000L)
                )
            }
            tasks.add(
                DownloadTask(normalized, "${pack.displayLabel} ASR", entries.getValue(normalized), File(dir, pack.fileName), required = true, estimatedBytes = pack.estimatedBytes)
            )

            val pendingTasks = tasks.filterNot { isTaskUpToDate(prefs, it, maxVersion) }
            val grandTotal = pendingTasks.sumOf { it.estimatedBytes }.coerceAtLeast(1L)
            var completedBaseBytes = 0L

            for (task in pendingTasks) {
                if (!coroutineContext.isActive) {
                    throw CancellationException("Download cancelled")
                }

                val taskResult = runCatching {
                    downloadAndGunzip(
                        url = task.entry.url,
                        destination = task.destination,
                        dir = dir
                    ) { fileRead, fileTotal ->
                        val weight = task.estimatedBytes
                        val currentScaled = if (fileTotal > 0L) {
                            (fileRead.toDouble() / fileTotal.toDouble() * weight.toDouble()).toLong()
                        } else {
                            fileRead.coerceAtMost(weight)
                        }
                        val overallRead = (completedBaseBytes + currentScaled).coerceAtMost(grandTotal)
                        val percent = ((overallRead * 100L) / grandTotal).toInt().coerceIn(0, 99)
                        onProgress(DownloadProgress(task.label, percent, overallRead, grandTotal))
                    }
                    prefs.edit {
                        putString(PREF_URL_PREFIX + task.code, task.entry.url)
                        putInt(PREF_VER_PREFIX + task.code, task.entry.version)
                        if (task.code == CODE_BN) {
                            putString(LEGACY_PREF_BN_URL, task.entry.url)
                            putInt(LEGACY_PREF_BN_VERSION, task.entry.version)
                        } else if (task.code == CODE_VAD) {
                            putString(LEGACY_PREF_VAD_URL, task.entry.url)
                            putInt(LEGACY_PREF_VAD_VERSION, task.entry.version)
                        } else if (task.code == CODE_PARA) {
                            putString(LEGACY_PREF_PARA_URL, task.entry.url)
                            putInt(LEGACY_PREF_PARA_VERSION, task.entry.version)
                        }
                    }
                }

                if (taskResult.isFailure) {
                    val err = taskResult.exceptionOrNull()
                    if (err is CancellationException || !task.required) {
                        if (err is CancellationException) throw err
                        Log.w(TAG, "Optional model ${task.code} failed to download; continuing", err)
                    } else {
                        return@withContext Result.failure(err ?: IOException("Failed to download ${task.code}"))
                    }
                }
                completedBaseBytes += task.estimatedBytes
            }

            val paths = getModelPaths(context, normalized)
                ?: return@withContext Result.failure(IOException("Downloaded model files are missing or empty"))

            withContext(Dispatchers.Main) {
                onProgress(DownloadProgress("Ready", 100, grandTotal, grandTotal))
            }
            Result.success(paths)
        } catch (e: CancellationException) {
            Result.failure(e)
        } catch (e: Exception) {
            Log.e(TAG, "TinyASR model download failed for $normalized", e)
            Result.failure(e)
        } finally {
            downloadMutex.unlock()
        }
    }

    /**
     * Ensures `tinylid.bin` is downloaded when the user already has multiple language packs installed.
     */
    suspend fun ensureLidDownloaded(
        context: Context,
        maxVersion: Int = TinyAsrNative.versionOrDefault()
    ): Result<File> = withContext(Dispatchers.IO) {
        getLidFile(context, maxVersion)?.let { return@withContext Result.success(it) }
        if (!downloadMutex.tryLock()) {
            return@withContext Result.failure(IOException("TinyASR download is already in progress"))
        }
        try {
            val dir = modelsDir(context)
            if (!dir.exists() && !dir.mkdirs()) {
                return@withContext Result.failure(IOException("Could not create TinyASR directory"))
            }
            val entries = fetchResolvedEntries(maxVersion)
            val entry = entries.getValue(CODE_LID)
            val dest = File(dir, FILE_LID)
            downloadAndGunzip(entry.url, dest, dir) { _, _ -> }
            context.prefs().edit {
                putString(PREF_URL_PREFIX + CODE_LID, entry.url)
                putInt(PREF_VER_PREFIX + CODE_LID, entry.version)
            }
            Result.success(dest)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            downloadMutex.unlock()
        }
    }

    private data class DownloadTask(
        val code: String,
        val label: String,
        val entry: ModelEntry,
        val destination: File,
        val required: Boolean,
        val estimatedBytes: Long
    )

    private fun isTaskUpToDate(prefs: SharedPreferences, task: DownloadTask, maxVersion: Int): Boolean {
        val savedVer = savedVersion(prefs, task.code)
        val savedUrl = savedUrl(prefs, task.code)
        return task.destination.isFile &&
            task.destination.length() > 0L &&
            savedVer == task.entry.version &&
            savedVer <= maxVersion &&
            savedUrl == task.entry.url
    }

    private suspend fun downloadAndGunzip(
        url: String,
        destination: File,
        dir: File,
        onProgress: suspend (bytesRead: Long, totalBytes: Long) -> Unit
    ) {
        val tmpGz = File(dir, "${destination.name}.tmp.gz")
        val tmpOut = File(dir, "${destination.name}.tmp")
        var connection: HttpURLConnection? = null
        try {
            tmpGz.delete()
            tmpOut.delete()

            connection = openConnectionWithRedirects(url, timeoutMs = 20_000)
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("HTTP $code downloading ${destination.name}")
            }

            val totalBytes = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                connection.contentLengthLong
            } else {
                connection.contentLength.toLong()
            }
            val buf = ByteArray(16 * 1024)
            var bytesReadTotal = 0L
            var lastReportedPct = -1

            connection.inputStream.use { input ->
                FileOutputStream(tmpGz).use { out ->
                    while (true) {
                        if (!coroutineContext.isActive) {
                            throw CancellationException("Download cancelled")
                        }
                        val n = input.read(buf)
                        if (n == -1) break
                        out.write(buf, 0, n)
                        bytesReadTotal += n
                        val pct = if (totalBytes > 0L) ((bytesReadTotal * 100L) / totalBytes).toInt() else -1
                        if (pct != lastReportedPct || totalBytes <= 0L) {
                            lastReportedPct = pct
                            withContext(Dispatchers.Main) {
                                onProgress(bytesReadTotal, totalBytes)
                            }
                        }
                    }
                    out.flush()
                }
            }

            if (!coroutineContext.isActive) {
                throw CancellationException("Download cancelled")
            }

            GZIPInputStream(FileInputStream(tmpGz)).use { gz ->
                FileOutputStream(tmpOut).use { out ->
                    while (true) {
                        if (!coroutineContext.isActive) {
                            throw CancellationException("Download cancelled")
                        }
                        val n = gz.read(buf)
                        if (n == -1) break
                        out.write(buf, 0, n)
                    }
                    out.flush()
                }
            }

            if (tmpOut.length() == 0L) {
                throw IOException("Unpacked file ${destination.name} is empty")
            }

            if (destination.exists()) {
                destination.delete()
            }
            if (!tmpOut.renameTo(destination)) {
                tmpOut.copyTo(destination, overwrite = true)
                tmpOut.delete()
            }
        } catch (e: Exception) {
            tmpOut.delete()
            throw e
        } finally {
            tmpGz.delete()
            connection?.disconnect()
        }
    }

    private fun openConnectionWithRedirects(initialUrl: String, timeoutMs: Int): HttpURLConnection {
        var urlStr = initialUrl
        var redirects = 0
        while (redirects < 8) {
            val parsedUrl = URL(urlStr)
            if (!parsedUrl.protocol.equals("https", ignoreCase = true)) {
                throw IOException("Refusing insecure redirect protocol: ${parsedUrl.protocol}")
            }
            val connection = (parsedUrl.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", "DASMO-Keyboard-TinyASR")
                setRequestProperty("Accept", "*/*")
            }
            val code = connection.responseCode
            if (code == HttpURLConnection.HTTP_MOVED_PERM ||
                code == HttpURLConnection.HTTP_MOVED_TEMP ||
                code == HttpURLConnection.HTTP_SEE_OTHER ||
                code == 307 || code == 308
            ) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (!location.isNullOrBlank()) {
                    urlStr = location
                    redirects++
                    continue
                }
            }
            return connection
        }
        throw IOException("Too many redirects ($redirects)")
    }
}

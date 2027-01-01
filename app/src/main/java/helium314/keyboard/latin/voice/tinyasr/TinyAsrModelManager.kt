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
 * Downloads, validates, unpacks, and tracks Telegram's TinyASR Bengali on-device models.
 * Follows INTEGRATION.md version resolution rules: for each code, selects the entry with
 * the highest `version <= tinyasr_version()`.
 */
object TinyAsrModelManager {
    private const val TAG = "TinyAsrModelMgr"

    const val MODELS_JSON_URL = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models.json"
    const val DEFAULT_BN_URL = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/bn.tzf.gz"
    const val DEFAULT_VAD_URL = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/silero_vad.onnx.gz"
    const val DEFAULT_PARA_URL = "https://huggingface.co/TelegramMessenger/TinyASR/resolve/main/models/tinypar.tpar.gz"
    const val DEFAULT_MODEL_VERSION = 10

    const val CODE_BN = "bn"
    const val CODE_VAD = "silero-vad"
    const val CODE_PARA = "tinypar"

    // Approximate total download size (34.17 + 1.85 + 0.68 MiB)
    const val APPROX_TOTAL_DOWNLOAD_BYTES = 38_480_000L
    // Require enough free space for downloaded .gz + unpacked .tzf/.onnx/.tpar files safely
    private const val MIN_REQUIRED_FREE_BYTES = 120L * 1024L * 1024L
    private val downloadMutex = Mutex()

    private const val DIR_NAME = "tinyasr"
    private const val FILE_BN = "bn.tzf"
    private const val FILE_VAD = "silero_vad.onnx"
    private const val FILE_PARA = "tinypar.tpar"

    private const val PREF_BN_VERSION = "tinyasr_bn_version"
    private const val PREF_BN_URL = "tinyasr_bn_url"
    private const val PREF_VAD_VERSION = "tinyasr_vad_version"
    private const val PREF_VAD_URL = "tinyasr_vad_url"
    private const val PREF_PARA_VERSION = "tinyasr_para_version"
    private const val PREF_PARA_URL = "tinyasr_para_url"

    data class ModelEntry(
        val code: String,
        val url: String,
        val version: Int
    )

    data class ModelPaths(
        val asrFile: File,
        val vadFile: File,
        val paraFile: File?
    )

    data class DownloadProgress(
        val stageLabel: String,
        val percent: Int,
        val bytesRead: Long,
        val totalBytes: Long
    )

    fun modelsDir(context: Context): File = File(context.filesDir, DIR_NAME)

    fun getModelPaths(context: Context): ModelPaths? {
        val dir = modelsDir(context)
        val bn = File(dir, FILE_BN)
        val vad = File(dir, FILE_VAD)
        val para = File(dir, FILE_PARA)
        if (!bn.isFile || bn.length() == 0L || !vad.isFile || vad.length() == 0L) {
            return null
        }
        return ModelPaths(
            asrFile = bn,
            vadFile = vad,
            paraFile = para.takeIf { it.isFile && it.length() > 0L }
        )
    }

    fun isModelReady(context: Context, maxVersion: Int = TinyAsrNative.versionOrDefault()): Boolean {
        val paths = getModelPaths(context) ?: return false
        val prefs = context.prefs()
        val bnVer = prefs.getInt(PREF_BN_VERSION, 0)
        val vadVer = prefs.getInt(PREF_VAD_VERSION, 0)
        if (bnVer <= 0 || vadVer <= 0) return false
        return bnVer <= maxVersion && vadVer <= maxVersion
    }

    fun getTotalInstalledSizeBytes(context: Context): Long {
        val dir = modelsDir(context)
        if (!dir.isDirectory) return 0L
        return dir.listFiles()?.filter { it.isFile && !it.name.endsWith(".tmp") && !it.name.endsWith(".gz") }
            ?.sumOf { it.length() } ?: 0L
    }

    fun deleteModels(context: Context) {
        val dir = modelsDir(context)
        if (dir.exists()) {
            dir.listFiles()?.forEach { it.delete() }
        }
        context.prefs().edit {
            remove(PREF_BN_VERSION)
            remove(PREF_BN_URL)
            remove(PREF_VAD_VERSION)
            remove(PREF_VAD_URL)
            remove(PREF_PARA_VERSION)
            remove(PREF_PARA_URL)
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

    private fun normalizeCode(code: String): String = code.lowercase().replace('_', '-')

    private fun defaultEntries(): Map<String, ModelEntry> = mapOf(
        CODE_BN to ModelEntry(CODE_BN, DEFAULT_BN_URL, DEFAULT_MODEL_VERSION),
        CODE_VAD to ModelEntry(CODE_VAD, DEFAULT_VAD_URL, DEFAULT_MODEL_VERSION),
        CODE_PARA to ModelEntry(CODE_PARA, DEFAULT_PARA_URL, DEFAULT_MODEL_VERSION)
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
                put(CODE_BN, resolved[CODE_BN] ?: fallback.getValue(CODE_BN))
                put(CODE_VAD, resolved[CODE_VAD] ?: fallback.getValue(CODE_VAD))
                put(CODE_PARA, resolved[CODE_PARA] ?: fallback.getValue(CODE_PARA))
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not fetch models.json; using defaults", e)
            defaultEntries()
        } finally {
            connection?.disconnect()
        }
    }

    suspend fun downloadModels(
        context: Context,
        maxVersion: Int = TinyAsrNative.versionOrDefault(),
        onProgress: (DownloadProgress) -> Unit
    ): Result<ModelPaths> = withContext(Dispatchers.IO) {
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
                onProgress(DownloadProgress("Preparing…", 0, 0L, APPROX_TOTAL_DOWNLOAD_BYTES))
            }

            val entries = fetchResolvedEntries(maxVersion)
            val prefs = context.prefs()

            val tasks = listOf(
                DownloadTask(CODE_VAD, "VAD", entries.getValue(CODE_VAD), File(dir, FILE_VAD), PREF_VAD_URL, PREF_VAD_VERSION, required = true),
                DownloadTask(CODE_PARA, "Formatter", entries.getValue(CODE_PARA), File(dir, FILE_PARA), PREF_PARA_URL, PREF_PARA_VERSION, required = false),
                DownloadTask(CODE_BN, "Bengali ASR", entries.getValue(CODE_BN), File(dir, FILE_BN), PREF_BN_URL, PREF_BN_VERSION, required = true)
            )

            // Estimate weights for smooth overall progress bar
            val estimatedSizes = mapOf(
                CODE_VAD to 1_940_000L,
                CODE_PARA to 715_000L,
                CODE_BN to 35_825_000L
            )
            var completedBaseBytes = 0L
            val grandTotal = tasks.sumOf { estimatedSizes[it.code] ?: 1_000_000L }

            for (task in tasks) {
                if (!coroutineContext.isActive) {
                    throw CancellationException("Download cancelled")
                }

                // Skip up-to-date unpacked file
                if (isTaskUpToDate(prefs, task, maxVersion)) {
                    completedBaseBytes += estimatedSizes[task.code] ?: 0L
                    continue
                }

                val taskResult = runCatching {
                    downloadAndGunzip(
                        url = task.entry.url,
                        destination = task.destination,
                        dir = dir
                    ) { fileRead, fileTotal ->
                        val weight = estimatedSizes[task.code] ?: 1_000_000L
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
                        putString(task.prefUrlKey, task.entry.url)
                        putInt(task.prefVersionKey, task.entry.version)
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
                completedBaseBytes += estimatedSizes[task.code] ?: 0L
            }

            val paths = getModelPaths(context)
                ?: return@withContext Result.failure(IOException("Downloaded model files are missing or empty"))

            withContext(Dispatchers.Main) {
                onProgress(DownloadProgress("Ready", 100, grandTotal, grandTotal))
            }
            Result.success(paths)
        } catch (e: CancellationException) {
            Result.failure(e)
        } catch (e: Exception) {
            Log.e(TAG, "TinyASR model download failed", e)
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
        val prefUrlKey: String,
        val prefVersionKey: String,
        val required: Boolean
    )

    private fun isTaskUpToDate(prefs: SharedPreferences, task: DownloadTask, maxVersion: Int): Boolean {
        val savedVer = prefs.getInt(task.prefVersionKey, 0)
        val savedUrl = prefs.getString(task.prefUrlKey, null)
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

            val totalBytes = connection.contentLength.toLong()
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

            // Unpack gzipped stream atomically to tmpOut, then rename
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
                // Fallback copy if rename across paths fails (unlikely in same dir)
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

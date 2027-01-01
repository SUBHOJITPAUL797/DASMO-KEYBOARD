// SPDX-License-Identifier: GPL-3.0-only
package helium314.keyboard.latin.voice.tinyasr

import helium314.keyboard.latin.utils.Log

/**
 * JNI bindings for Telegram's on-device TinyASR C API (libtinyasr_jni.so).
 * Gracefully reports [isLibraryLoaded] = false when built without native static libraries.
 */
object TinyAsrNative {
    private const val TAG = "TinyAsrNative"
    const val DEFAULT_EXPECTED_VERSION = 10

    val isLibraryLoaded: Boolean = try {
        System.loadLibrary("tinyasr_jni")
        true
    } catch (t: UnsatisfiedLinkError) {
        Log.w(TAG, "libtinyasr_jni.so not available in this build; TinyASR disabled", t)
        false
    } catch (t: Throwable) {
        Log.e(TAG, "Unexpected error loading libtinyasr_jni.so", t)
        false
    }

    fun versionOrDefault(): Int {
        if (!isLibraryLoaded) return DEFAULT_EXPECTED_VERSION
        return try {
            nativeVersion()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed to query nativeVersion()", t)
            DEFAULT_EXPECTED_VERSION
        }
    }

    fun lastError(): String {
        if (!isLibraryLoaded) return "Native TinyASR library is not loaded"
        return try {
            nativeLastError()?.toString(Charsets.UTF_8).orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    fun getLang(modelsPtr: Long, index: Int): String? {
        if (!isLibraryLoaded || modelsPtr == 0L || index < 0) return null
        return nativeGetLang(modelsPtr, index)?.toString(Charsets.UTF_8)
    }

    fun sessionPushJson(sessionPtr: Long, pcm: FloatArray, count: Int): String? {
        if (!isLibraryLoaded || sessionPtr == 0L || count <= 0) return null
        return nativeSessionPush(sessionPtr, pcm, count)?.toString(Charsets.UTF_8)
    }

    fun sessionFinishJson(sessionPtr: Long): String? {
        if (!isLibraryLoaded || sessionPtr == 0L) return null
        return nativeSessionFinish(sessionPtr)?.toString(Charsets.UTF_8)
    }

    fun lidDetect(
        lidPtr: Long,
        pcm: FloatArray,
        count: Int,
        candidates: String
    ): Pair<String, Float>? {
        if (!isLibraryLoaded || lidPtr == 0L || count <= 0) return null
        val raw = nativeLidDetect(lidPtr, pcm, count, candidates)?.toString(Charsets.UTF_8) ?: return null
        val sep = raw.lastIndexOf(':')
        if (sep <= 0 || sep >= raw.lastIndex) return null
        val lang = raw.substring(0, sep)
        val prob = raw.substring(sep + 1).toFloatOrNull() ?: return null
        return lang to prob
    }

    @JvmStatic external fun nativeVersion(): Int
    @JvmStatic external fun nativePinThreadToBigCores(): Int
    @JvmStatic external fun nativeLastError(): ByteArray?
    @JvmStatic external fun nativeLoadFile(
        asrPath: String,
        vadPath: String,
        paraPath: String?,
        threads: Int
    ): Long
    @JvmStatic external fun nativeFree(modelsPtr: Long)
    @JvmStatic external fun nativeChunkMs(modelsPtr: Long): Int
    @JvmStatic external fun nativeLangCount(modelsPtr: Long): Int
    @JvmStatic external fun nativeGetLang(modelsPtr: Long, index: Int): ByteArray?
    @JvmStatic external fun nativeSessionNew(
        modelsPtr: Long,
        lang: String,
        beam: Int,
        lowCpu: Int
    ): Long
    @JvmStatic external fun nativeSessionPush(sessionPtr: Long, pcm: FloatArray, count: Int): ByteArray?
    @JvmStatic external fun nativeSessionFinish(sessionPtr: Long): ByteArray?
    @JvmStatic external fun nativeSessionFree(sessionPtr: Long)
    @JvmStatic external fun nativeLidLoadFile(lidPath: String, vadPath: String?, threads: Int): Long
    @JvmStatic external fun nativeLidFree(lidPtr: Long)
    @JvmStatic external fun nativeLidDetect(
        lidPtr: Long,
        pcm: FloatArray,
        count: Int,
        candidates: String
    ): ByteArray?
}

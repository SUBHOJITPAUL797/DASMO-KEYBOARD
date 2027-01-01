/* SPDX-License-Identifier: GPL-3.0-only */
#ifndef _GNU_SOURCE
#define _GNU_SOURCE
#endif
#include <jni.h>
#include <android/log.h>
#include <sched.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "tinyasr.h"

#define LOG_TAG "TinyAsrJNI"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

static _Thread_local char g_last_err[512];

static void clear_last_err(void) {
    g_last_err[0] = '\0';
}

static void set_last_err(const char *msg) {
    if (!msg) {
        g_last_err[0] = '\0';
        return;
    }
    strncpy(g_last_err, msg, sizeof(g_last_err) - 1);
    g_last_err[sizeof(g_last_err) - 1] = '\0';
}

static double monotonic_seconds(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return 0.0;
    }
    return (double)ts.tv_sec + (double)ts.tv_nsec * 1e-9;
}

static int pin_to_big_cores(void) {
    int cap[CPU_SETSIZE];
    int n = 0;
    int max_cap = 0;
    int big = 0;

    for (; n < CPU_SETSIZE; n++) {
        char path[80];
        snprintf(path, sizeof(path), "/sys/devices/system/cpu/cpu%d/cpu_capacity", n);
        FILE *f = fopen(path, "r");
        if (f == NULL) {
            break;
        }
        if (fscanf(f, "%d", &cap[n]) != 1) {
            cap[n] = 0;
        }
        fclose(f);
        if (cap[n] > max_cap) {
            max_cap = cap[n];
        }
    }

    if (n <= 0 || max_cap <= 0) {
        return 0;
    }

    cpu_set_t set;
    CPU_ZERO(&set);
    for (int i = 0; i < n; i++) {
        if (cap[i] * 10 >= max_cap * 9) {
            CPU_SET(i, &set);
            big++;
        }
    }
    if (big > 0) {
        if (sched_setaffinity(0, sizeof(set), &set) != 0) {
            return 0;
        }
    }
    return big;
}

static jbyteArray utf8_to_jbytearray(JNIEnv *env, const char *s) {
    if (!s) {
        return NULL;
    }
    size_t len = strlen(s);
    if (len == 0) {
        return (*env)->NewByteArray(env, 0);
    }
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
    if (!arr) {
        return NULL;
    }
    (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)s);
    return arr;
}

JNIEXPORT jint JNICALL
Java_helium314_keyboard_latin_voice_tinyasr_TinyAsrNative_nativeVersion(
        JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jint)tinyasr_version();
}

JNIEXPORT jint JNICALL
Java_helium314_keyboard_latin_voice_tinyasr_TinyAsrNative_nativePinThreadToBigCores(
        JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return (jint)pin_to_big_cores();
}

JNIEXPORT jbyteArray JNICALL
Java_helium314_keyboard_latin_voice_tinyasr_TinyAsrNative_nativeLastError(
        JNIEnv *env, jclass clazz) {
    (void)clazz;
    return utf8_to_jbytearray(env, g_last_err);
}

JNIEXPORT jlong JNICALL
Java_helium314_keyboard_latin_voice_tinyasr_TinyAsrNative_nativeLoadFile(
        JNIEnv *env, jclass clazz,
        jstring asr_path_j, jstring vad_path_j, jstring para_path_j, jint threads) {
    (void)clazz;
    clear_last_err();
    if (!asr_path_j || !vad_path_j) {
        set_last_err("Missing ASR or VAD model path");
        return 0L;
    }

    const char *asr_path = (*env)->GetStringUTFChars(env, asr_path_j, NULL);
    const char *vad_path = (*env)->GetStringUTFChars(env, vad_path_j, NULL);
    if (!asr_path || !vad_path) {
        if (asr_path) (*env)->ReleaseStringUTFChars(env, asr_path_j, asr_path);
        if (vad_path) (*env)->ReleaseStringUTFChars(env, vad_path_j, vad_path);
        set_last_err("Failed to read model path strings");
        return 0L;
    }

    tinyasr_models *models = tinyasr_load_file(asr_path, vad_path, g_last_err, sizeof(g_last_err));
    (*env)->ReleaseStringUTFChars(env, asr_path_j, asr_path);
    (*env)->ReleaseStringUTFChars(env, vad_path_j, vad_path);

    if (!models) {
        LOGE("tinyasr_load_file failed: %s", g_last_err);
        return 0L;
    }

    if (para_path_j != NULL) {
        const char *para_path = (*env)->GetStringUTFChars(env, para_path_j, NULL);
        if (para_path && para_path[0] != '\0') {
            char para_err[256] = {0};
            if (tinyasr_set_para_file(models, para_path, para_err, sizeof(para_err)) != 1) {
                LOGE("tinyasr_set_para_file warning (continuing without paragraph model): %s", para_err);
            }
        }
        if (para_path) {
            (*env)->ReleaseStringUTFChars(env, para_path_j, para_path);
        }
    }

    uint32_t effective_threads = threads > 0 ? (uint32_t)threads : 1u;
    if (effective_threads > 4u) {
        effective_threads = 4u;
    }
    tinyasr_set_threads(models, effective_threads);
    LOGI("Loaded TinyASR v%u with %u thread(s), chunk=%u ms, langs=%u",
         tinyasr_version(), effective_threads, tinyasr_chunk_ms(models), tinyasr_lang_count(models));
    return (jlong)(intptr_t)models;
}

JNIEXPORT void JNICALL
Java_helium314_keyboard_latin_voice_tinyasr_TinyAsrNative_nativeFree(
        JNIEnv *env, jclass clazz, jlong models_ptr) {
    (void)env;
    (void)clazz;
    if (models_ptr != 0L) {
        tinyasr_free((tinyasr_models *)(intptr_t)models_ptr);
    }
}

JNIEXPORT jint JNICALL
Java_helium314_keyboard_latin_voice_tinyasr_TinyAsrNative_nativeChunkMs(
        JNIEnv *env, jclass clazz, jlong models_ptr) {
    (void)env;
    (void)clazz;
    if (models_ptr == 0L) return 0;
    return (jint)tinyasr_chunk_ms((const tinyasr_models *)(intptr_t)models_ptr);
}

JNIEXPORT jint JNICALL
Java_helium314_keyboard_latin_voice_tinyasr_TinyAsrNative_nativeLangCount(
        JNIEnv *env, jclass clazz, jlong models_ptr) {
    (void)env;
    (void)clazz;
    if (models_ptr == 0L) return 0;
    return (jint)tinyasr_lang_count((const tinyasr_models *)(intptr_t)models_ptr);
}

JNIEXPORT jbyteArray JNICALL
Java_helium314_keyboard_latin_voice_tinyasr_TinyAsrNative_nativeGetLang(
        JNIEnv *env, jclass clazz, jlong models_ptr, jint index) {
    (void)clazz;
    if (models_ptr == 0L || index < 0) return NULL;
    const char *lang = tinyasr_lang((const tinyasr_models *)(intptr_t)models_ptr, (uint32_t)index);
    return utf8_to_jbytearray(env, lang);
}

JNIEXPORT jlong JNICALL
Java_helium314_keyboard_latin_voice_tinyasr_TinyAsrNative_nativeSessionNew(
        JNIEnv *env, jclass clazz,
        jlong models_ptr, jstring lang_j, jint beam, jint low_cpu) {
    (void)clazz;
    clear_last_err();
    if (models_ptr == 0L || !lang_j) {
        set_last_err("Invalid models pointer or language");
        return 0L;
    }

    const char *lang = (*env)->GetStringUTFChars(env, lang_j, NULL);
    if (!lang) {
        set_last_err("Failed to read language string");
        return 0L;
    }

    tinyasr_session *session = tinyasr_session_new(
            (const tinyasr_models *)(intptr_t)models_ptr,
            lang,
            monotonic_seconds,
            beam > 0 ? (uint32_t)beam : 0u,
            low_cpu != 0 ? 1 : 0,
            g_last_err,
            sizeof(g_last_err));
    (*env)->ReleaseStringUTFChars(env, lang_j, lang);

    if (!session) {
        LOGE("tinyasr_session_new failed: %s", g_last_err);
        return 0L;
    }
    return (jlong)(intptr_t)session;
}

JNIEXPORT jbyteArray JNICALL
Java_helium314_keyboard_latin_voice_tinyasr_TinyAsrNative_nativeSessionPush(
        JNIEnv *env, jclass clazz, jlong session_ptr, jfloatArray pcm_j, jint count) {
    (void)clazz;
    if (session_ptr == 0L || !pcm_j || count <= 0) {
        return NULL;
    }

    jsize arr_len = (*env)->GetArrayLength(env, pcm_j);
    if (count > arr_len) {
        count = arr_len;
    }

    jfloat *pcm = (*env)->GetFloatArrayElements(env, pcm_j, NULL);
    if (!pcm) {
        return NULL;
    }

    const char *json = tinyasr_session_push(
            (tinyasr_session *)(intptr_t)session_ptr,
            (const float *)pcm,
            (size_t)count);
    (*env)->ReleaseFloatArrayElements(env, pcm_j, pcm, JNI_ABORT);

    return utf8_to_jbytearray(env, json);
}

JNIEXPORT jbyteArray JNICALL
Java_helium314_keyboard_latin_voice_tinyasr_TinyAsrNative_nativeSessionFinish(
        JNIEnv *env, jclass clazz, jlong session_ptr) {
    (void)clazz;
    if (session_ptr == 0L) {
        return NULL;
    }
    const char *json = tinyasr_session_finish((tinyasr_session *)(intptr_t)session_ptr);
    return utf8_to_jbytearray(env, json);
}

JNIEXPORT void JNICALL
Java_helium314_keyboard_latin_voice_tinyasr_TinyAsrNative_nativeSessionFree(
        JNIEnv *env, jclass clazz, jlong session_ptr) {
    (void)env;
    (void)clazz;
    if (session_ptr != 0L) {
        tinyasr_session_free((tinyasr_session *)(intptr_t)session_ptr);
    }
}

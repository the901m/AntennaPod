/*
 * JNI wrapper around the tinyasr C API (https://github.com/dkaraush/tinyasr).
 * Tinyasr is licensed under GPL-3.0-or-later.
 */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <android/log.h>

#include "tinyasr.h"
#include "tinylid.h"

#define LOG_TAG "TinyasrJni"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define TINYASR_JNI_NAME(name) Java_de_danoeh_antennapod_transcription_TinyasrNative_##name

static void throwIoException(JNIEnv *env, const char *msg) {
    if (msg == NULL) {
        msg = "Unknown tinyasr error";
    }
    jclass cls = (*env)->FindClass(env, "java/io/IOException");
    if (cls != NULL) {
        (*env)->ThrowNew(env, cls, msg);
    } else {
        LOGE("%s", msg);
    }
}

jint JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) vm;
    (void) reserved;
    return JNI_VERSION_1_6;
}

/*
 * Class:     TinyasrNative
 * Method:    loadModels
 * Signature: ([B[B)J
 */
JNIEXPORT jlong JNICALL TINYASR_JNI_NAME(loadModels)
        (JNIEnv *env, jclass clazz, jbyteArray asr, jbyteArray vad) {
    (void) clazz;
    if (asr == NULL || vad == NULL) {
        throwIoException(env, "Model data is null");
        return 0;
    }
    jsize asrLen = (*env)->GetArrayLength(env, asr);
    jsize vadLen = (*env)->GetArrayLength(env, vad);
    jbyte *asrPtr = (*env)->GetByteArrayElements(env, asr, NULL);
    jbyte *vadPtr = (*env)->GetByteArrayElements(env, vad, NULL);
    char err[512];
    err[0] = '\0';
    tinyasr_models *models = NULL;
    if (asrPtr != NULL && vadPtr != NULL) {
        models = tinyasr_load((const uint8_t *) asrPtr, (size_t) asrLen,
                (const uint8_t *) vadPtr, (size_t) vadLen, err, sizeof(err));
    }
    if (asrPtr != NULL) {
        (*env)->ReleaseByteArrayElements(env, asr, asrPtr, JNI_ABORT);
    }
    if (vadPtr != NULL) {
        (*env)->ReleaseByteArrayElements(env, vad, vadPtr, JNI_ABORT);
    }
    if (models == NULL) {
        throwIoException(env, err);
        return 0;
    }
    return (jlong) (intptr_t) models;
}

JNIEXPORT void JNICALL TINYASR_JNI_NAME(setThreads)
        (JNIEnv *env, jclass clazz, jlong models, jint threads) {
    (void) env;
    (void) clazz;
    tinyasr_set_threads((tinyasr_models *) (intptr_t) models, (uint32_t) threads);
}

JNIEXPORT void JNICALL TINYASR_JNI_NAME(modelsFree)
        (JNIEnv *env, jclass clazz, jlong models) {
    (void) env;
    (void) clazz;
    tinyasr_free((tinyasr_models *) (intptr_t) models);
}

/*
 * Class:     TinyasrNative
 * Method:    newSession
 * Signature: (JLjava/lang/String;)J
 */
JNIEXPORT jlong JNICALL TINYASR_JNI_NAME(newSession)
        (JNIEnv *env, jclass clazz, jlong models, jstring langs) {
    (void) clazz;
    if (models == 0) {
        return 0;
    }
    const char *langsPtr = NULL;
    if (langs != NULL) {
        langsPtr = (*env)->GetStringUTFChars(env, langs, NULL);
    }
    tinyasr_session *session = tinyasr_session_new((const tinyasr_models *) (intptr_t) models,
            langsPtr, NULL, NULL, 0, 0);
    if (langsPtr != NULL) {
        (*env)->ReleaseStringUTFChars(env, langs, langsPtr);
    }
    return (jlong) (intptr_t) session;
}

/*
 * Class:     TinyasrNative
 * Method:    sessionPush
 * Signature: (J[FII)Ljava/lang/String;
 */
JNIEXPORT jstring JNICALL TINYASR_JNI_NAME(sessionPush)
        (JNIEnv *env, jclass clazz, jlong session, jfloatArray audio, jint length) {
    (void) clazz;
    if (session == 0 || audio == NULL || length <= 0) {
        return NULL;
    }
    jfloat *audioPtr = (*env)->GetFloatArrayElements(env, audio, NULL);
    if (audioPtr == NULL) {
        return NULL;
    }
    const char *json = tinyasr_session_push((tinyasr_session *) (intptr_t) session,
            audioPtr, (size_t) length);
    (*env)->ReleaseFloatArrayElements(env, audio, audioPtr, JNI_ABORT);
    if (json == NULL) {
        return NULL;
    }
    return (*env)->NewStringUTF(env, json);
}

JNIEXPORT jstring JNICALL TINYASR_JNI_NAME(sessionFinish)
        (JNIEnv *env, jclass clazz, jlong session) {
    (void) clazz;
    if (session == 0) {
        return NULL;
    }
    const char *json = tinyasr_session_finish((tinyasr_session *) (intptr_t) session);
    if (json == NULL) {
        return NULL;
    }
    return (*env)->NewStringUTF(env, json);
}

JNIEXPORT jstring JNICALL TINYASR_JNI_NAME(sessionLang)
        (JNIEnv *env, jclass clazz, jlong session) {
    (void) clazz;
    if (session == 0) {
        return NULL;
    }
    const char *lang = tinyasr_session_lang((const tinyasr_session *) (intptr_t) session);
    if (lang == NULL) {
        return NULL;
    }
    return (*env)->NewStringUTF(env, lang);
}

JNIEXPORT void JNICALL TINYASR_JNI_NAME(sessionFree)
        (JNIEnv *env, jclass clazz, jlong session) {
    (void) env;
    (void) clazz;
    tinyasr_session_free((tinyasr_session *) (intptr_t) session);
}

/*
 * Class:     TinyasrNative
 * Method:    fileNew
 * Signature: (JLjava/lang/String;)J
 */
JNIEXPORT jlong JNICALL TINYASR_JNI_NAME(fileNew)
        (JNIEnv *env, jclass clazz, jlong models, jstring langs) {
    (void) env;
    (void) clazz;
    if (models == 0) {
        return 0;
    }
    const char *langsPtr = NULL;
    if (langs != NULL) {
        langsPtr = (*env)->GetStringUTFChars(env, langs, NULL);
    }
    tinyasr_file *file = tinyasr_file_new((const tinyasr_models *) (intptr_t) models, langsPtr, 0);
    if (langsPtr != NULL) {
        (*env)->ReleaseStringUTFChars(env, langs, langsPtr);
    }
    return (jlong) (intptr_t) file;
}

/*
 * Class:     TinyasrNative
 * Method:    filePush
 * Signature: (J[FI)V
 */
JNIEXPORT void JNICALL TINYASR_JNI_NAME(filePush)
        (JNIEnv *env, jclass clazz, jlong file, jfloatArray audio, jint length) {
    (void) clazz;
    if (file == 0 || audio == NULL || length <= 0) {
        return;
    }
    jfloat *audioPtr = (*env)->GetFloatArrayElements(env, audio, NULL);
    if (audioPtr != NULL) {
        tinyasr_file_push((tinyasr_file *) (intptr_t) file, audioPtr, (size_t) length);
        (*env)->ReleaseFloatArrayElements(env, audio, audioPtr, JNI_ABORT);
    }
}

JNIEXPORT void JNICALL TINYASR_JNI_NAME(fileFinish)
        (JNIEnv *env, jclass clazz, jlong file) {
    (void) env;
    (void) clazz;
    if (file != 0) {
        tinyasr_file_finish((tinyasr_file *) (intptr_t) file);
    }
}

JNIEXPORT jstring JNICALL TINYASR_JNI_NAME(fileNext)
        (JNIEnv *env, jclass clazz, jlong file) {
    (void) clazz;
    if (file == 0) {
        return NULL;
    }
    const char *json = tinyasr_file_next((tinyasr_file *) (intptr_t) file);
    if (json == NULL) {
        return NULL;
    }
    return (*env)->NewStringUTF(env, json);
}

JNIEXPORT jfloat JNICALL TINYASR_JNI_NAME(fileProgress)
        (JNIEnv *env, jclass clazz, jlong file) {
    (void) env;
    (void) clazz;
    return tinyasr_file_progress((const tinyasr_file *) (intptr_t) file);
}

JNIEXPORT void JNICALL TINYASR_JNI_NAME(fileFree)
        (JNIEnv *env, jclass clazz, jlong file) {
    (void) env;
    (void) clazz;
    tinyasr_file_free((tinyasr_file *) (intptr_t) file);
}

/*
 * Class:     TinyasrNative
 * Method:    lidLoad
 * Signature: ([B)J
 */
JNIEXPORT jlong JNICALL TINYASR_JNI_NAME(lidLoad)
        (JNIEnv *env, jclass clazz, jbyteArray model) {
    (void) clazz;
    if (model == NULL) {
        return 0;
    }
    jsize len = (*env)->GetArrayLength(env, model);
    jbyte *ptr = (*env)->GetByteArrayElements(env, model, NULL);
    TinylidModel *lid = NULL;
    if (ptr != NULL) {
        lid = tinylid_load((const uint8_t *) ptr, (size_t) len);
    }
    if (ptr != NULL) {
        (*env)->ReleaseByteArrayElements(env, model, ptr, JNI_ABORT);
    }
    if (lid == NULL) {
        throwIoException(env, "tinylid_load failed: invalid model data");
        return 0;
    }
    return (jlong) (intptr_t) lid;
}

/*
 * Class:     TinyasrNative
 * Method:    lidPredict
 * Signature: (J[FIII)Ljava/lang/String;
 * Returns the language code with the highest probability, or NULL on error.
 */
JNIEXPORT jstring JNICALL TINYASR_JNI_NAME(lidPredict)
        (JNIEnv *env, jclass clazz, jlong lid, jfloatArray audio, jint length, jint sampleRate) {
    (void) clazz;
    if (lid == 0 || audio == NULL || length <= 0 || sampleRate <= 0) {
        return NULL;
    }
    TinylidModel *model = (TinylidModel *) (intptr_t) lid;
    uint32_t num = tinylid_num_languages(model);
    if (num == 0) {
        return NULL;
    }
    float *probs = malloc(num * sizeof(float));
    jfloat *audioPtr = (*env)->GetFloatArrayElements(env, audio, NULL);
    jstring result = NULL;
    if (probs != NULL && audioPtr != NULL) {
        int32_t ret = tinylid_predict(model, audioPtr, (size_t) length, (uint32_t) sampleRate, 0, probs);
        if (ret == 0) {
            uint32_t best = 0;
            for (uint32_t i = 1; i < num; i++) {
                if (probs[i] > probs[best]) {
                    best = i;
                }
            }
            const char *lang = tinylid_language(model, best);
            if (lang != NULL) {
                result = (*env)->NewStringUTF(env, lang);
            }
        } else {
            LOGE("tinylid_predict returned %d", ret);
        }
    }
    if (audioPtr != NULL) {
        (*env)->ReleaseFloatArrayElements(env, audio, audioPtr, JNI_ABORT);
    }
    free(probs);
    return result;
}

JNIEXPORT void JNICALL TINYASR_JNI_NAME(lidFree)
        (JNIEnv *env, jclass clazz, jlong lid) {
    (void) env;
    (void) clazz;
    tinylid_free((TinylidModel *) (intptr_t) lid);
}

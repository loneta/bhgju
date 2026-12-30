#include <jni.h>
#include <android/log.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "tinyasr.h"
#include "ahramit_parser.h"
#include "ahramit_planner.h"
#include "ahramit_tokenizer.h"

#define LOG_TAG "AhramitNative"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

static uint8_t *read_file(const char *path, size_t *length, char *error, size_t error_size) {
    FILE *file = fopen(path, "rb");
    if (file == NULL) {
        snprintf(error, error_size, "cannot open %s", path);
        return NULL;
    }
    if (fseek(file, 0, SEEK_END) != 0) {
        snprintf(error, error_size, "cannot seek %s", path);
        fclose(file);
        return NULL;
    }
    long size = ftell(file);
    if (size <= 0 || fseek(file, 0, SEEK_SET) != 0) {
        snprintf(error, error_size, "invalid file size: %s", path);
        fclose(file);
        return NULL;
    }
    uint8_t *buffer = (uint8_t *)malloc((size_t)size);
    if (buffer == NULL) {
        snprintf(error, error_size, "not enough memory for %s", path);
        fclose(file);
        return NULL;
    }
    size_t read_count = fread(buffer, 1, (size_t)size, file);
    fclose(file);
    if (read_count != (size_t)size) {
        snprintf(error, error_size, "could not read %s", path);
        free(buffer);
        return NULL;
    }
    *length = read_count;
    return buffer;
}

static jstring copy_utf8(JNIEnv *env, const char *text) {
    return text == NULL ? NULL : (*env)->NewStringUTF(env, text);
}

JNIEXPORT jint JNICALL
Java_ir_ahramit_app_AhramitNative_nativeVersion(JNIEnv *env, jclass type) {
    (void)env;
    (void)type;
    return (jint)tinyasr_version();
}

JNIEXPORT jlong JNICALL
Java_ir_ahramit_app_AhramitNative_nativeLoadPaths(JNIEnv *env, jclass type,
                                                   jstring model_path, jstring vad_path,
                                                   jint threads) {
    (void)type;
    if (model_path == NULL || vad_path == NULL) return 0;

    const char *model_name = (*env)->GetStringUTFChars(env, model_path, NULL);
    const char *vad_name = (*env)->GetStringUTFChars(env, vad_path, NULL);
    if (model_name == NULL || vad_name == NULL) {
        if (model_name != NULL) (*env)->ReleaseStringUTFChars(env, model_path, model_name);
        if (vad_name != NULL) (*env)->ReleaseStringUTFChars(env, vad_path, vad_name);
        return 0;
    }

    char error[512] = {0};
    size_t model_size = 0;
    size_t vad_size = 0;
    uint8_t *model_bytes = read_file(model_name, &model_size, error, sizeof(error));
    uint8_t *vad_bytes = model_bytes == NULL ? NULL : read_file(vad_name, &vad_size, error, sizeof(error));
    (*env)->ReleaseStringUTFChars(env, model_path, model_name);
    (*env)->ReleaseStringUTFChars(env, vad_path, vad_name);

    if (model_bytes == NULL || vad_bytes == NULL) {
        LOGE("model read failed: %s", error);
        free(model_bytes);
        free(vad_bytes);
        return 0;
    }

    tinyasr_models *models = tinyasr_load(model_bytes, model_size, vad_bytes, vad_size,
                                         error, sizeof(error));
    free(model_bytes);
    free(vad_bytes);
    if (models == NULL) {
        LOGE("tinyasr_load failed: %s", error);
        return 0;
    }
    tinyasr_set_threads(models, threads > 0 ? (uint32_t)threads : 1U);
    return (jlong)(intptr_t)models;
}

JNIEXPORT void JNICALL
Java_ir_ahramit_app_AhramitNative_nativeFree(JNIEnv *env, jclass type, jlong handle) {
    (void)env;
    (void)type;
    tinyasr_free((tinyasr_models *)(intptr_t)handle);
}

JNIEXPORT jlong JNICALL
Java_ir_ahramit_app_AhramitNative_nativeSessionNew(JNIEnv *env, jclass type,
                                                    jlong models_handle, jstring languages,
                                                    jstring start_language, jint beam) {
    (void)type;
    const tinyasr_models *models = (const tinyasr_models *)(intptr_t)models_handle;
    if (models == NULL) return 0;
    const char *language_text = languages == NULL ? NULL : (*env)->GetStringUTFChars(env, languages, NULL);
    const char *start_text = start_language == NULL ? NULL : (*env)->GetStringUTFChars(env, start_language, NULL);
    if (languages != NULL && language_text == NULL) return 0;
    if (start_language != NULL && start_text == NULL) {
        if (language_text != NULL) (*env)->ReleaseStringUTFChars(env, languages, language_text);
        return 0;
    }

    tinyasr_session *session = tinyasr_session_new(models, language_text, start_text, NULL,
                                                   beam > 0 ? (uint32_t)beam : 0U);
    if (language_text != NULL) (*env)->ReleaseStringUTFChars(env, languages, language_text);
    if (start_text != NULL) (*env)->ReleaseStringUTFChars(env, start_language, start_text);
    return (jlong)(intptr_t)session;
}

JNIEXPORT jstring JNICALL
Java_ir_ahramit_app_AhramitNative_nativeSessionPush(JNIEnv *env, jclass type,
                                                      jlong session_handle, jfloatArray pcm,
                                                      jint sample_count) {
    (void)type;
    tinyasr_session *session = (tinyasr_session *)(intptr_t)session_handle;
    if (session == NULL || pcm == NULL || sample_count <= 0) return NULL;
    jsize array_length = (*env)->GetArrayLength(env, pcm);
    if (sample_count > array_length) return NULL;
    jfloat *samples = (*env)->GetFloatArrayElements(env, pcm, NULL);
    if (samples == NULL) return NULL;
    const char *events = tinyasr_session_push(session, samples, (size_t)sample_count);
    jstring result = copy_utf8(env, events);
    (*env)->ReleaseFloatArrayElements(env, pcm, samples, JNI_ABORT);
    return result;
}

JNIEXPORT jstring JNICALL
Java_ir_ahramit_app_AhramitNative_nativeSessionFinish(JNIEnv *env, jclass type, jlong handle) {
    (void)type;
    return copy_utf8(env, tinyasr_session_finish((tinyasr_session *)(intptr_t)handle));
}

JNIEXPORT void JNICALL
Java_ir_ahramit_app_AhramitNative_nativeSessionFree(JNIEnv *env, jclass type, jlong handle) {
    (void)env;
    (void)type;
    tinyasr_session_free((tinyasr_session *)(intptr_t)handle);
}


JNIEXPORT jstring JNICALL
Java_ir_ahramit_app_AhramitNative_nativeParseTask(JNIEnv *env, jclass type, jstring input) {
    (void)type;
    if (input == NULL) return NULL;
    const char *text = (*env)->GetStringUTFChars(env, input, NULL);
    if (text == NULL) return NULL;
    char *result = ahramit_parse_task(text);
    (*env)->ReleaseStringUTFChars(env, input, text);
    if (result == NULL) return NULL;
    jstring output = copy_utf8(env, result);
    ahramit_free_string(result);
    return output;
}


JNIEXPORT jstring JNICALL
Java_ir_ahramit_app_AhramitNative_nativeParseTasks(
    JNIEnv *env, jclass type, jstring input, jint current_weekday
) {
    (void)type;
    if (input == NULL) return NULL;
    const char *text = (*env)->GetStringUTFChars(env, input, NULL);
    if (text == NULL) return NULL;
    char *result = ahramit_parse_tasks(text, (int)current_weekday);
    (*env)->ReleaseStringUTFChars(env, input, text);
    if (result == NULL) return NULL;
    jstring output = copy_utf8(env, result);
    ahramit_free_string(result);
    return output;
}

JNIEXPORT jstring JNICALL
Java_ir_ahramit_app_AhramitNative_nativeRecommend(JNIEnv *env, jclass type, jstring input) {
    (void)type;
    if (input == NULL) return NULL;

    const char *text = (*env)->GetStringUTFChars(env, input, NULL);
    if (text == NULL) return NULL;

    char *result = ahramit_recommend(text);
    (*env)->ReleaseStringUTFChars(env, input, text);

    if (result == NULL) return NULL;

    jstring output = copy_utf8(env, result);
    ahramit_planner_free_string(result);
    return output;
}


JNIEXPORT jlong JNICALL
Java_ir_ahramit_app_AhramitNative_nativeLoadTokenizer(
    JNIEnv *env, jclass type, jstring path
) {
    (void)type;
    if (path == NULL) return 0;

    const char *value = (*env)->GetStringUTFChars(env, path, NULL);
    if (value == NULL) return 0;

    void *handle = ahramit_tokenizer_load(value);
    (*env)->ReleaseStringUTFChars(env, path, value);

    return (jlong)(intptr_t)handle;
}

JNIEXPORT jstring JNICALL
Java_ir_ahramit_app_AhramitNative_nativeTokenizerEncode(
    JNIEnv *env, jclass type, jlong handle, jstring input
) {
    (void)type;
    if (handle == 0 || input == NULL) return NULL;

    const char *value = (*env)->GetStringUTFChars(env, input, NULL);
    if (value == NULL) return NULL;

    char *result = ahramit_tokenizer_encode_json(
        (void *)(intptr_t)handle, value
    );
    (*env)->ReleaseStringUTFChars(env, input, value);

    if (result == NULL) return NULL;

    jstring output = copy_utf8(env, result);
    ahramit_planner_free_string(result);
    return output;
}

JNIEXPORT void JNICALL
Java_ir_ahramit_app_AhramitNative_nativeFreeTokenizer(
    JNIEnv *env, jclass type, jlong handle
) {
    (void)env;
    (void)type;
    if (handle != 0) {
        ahramit_tokenizer_free((void *)(intptr_t)handle);
    }
}

#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include "tinyasr.h"

#define METHOD(name) Java_ai_opencode_feature_composer_TinyAsr_##name

typedef struct {
    tinyasr_models *models;
    tinyasr_session *session;
} Recording;

JNIEXPORT jlong JNICALL METHOD(open)(JNIEnv *env, jobject self, jstring asr, jstring vad) {
    const char *a = (*env)->GetStringUTFChars(env, asr, NULL);
    if (!a) return 0;
    const char *v = (*env)->GetStringUTFChars(env, vad, NULL);
    Recording *r = v ? calloc(1, sizeof(*r)) : NULL;
    if (r) {
        r->models = tinyasr_load_file(a, v, NULL, 0);
        r->session = tinyasr_session_new(r->models, "tr", NULL, 4, 1, NULL, 0);
        if (!r->session) {
            tinyasr_free(r->models);
            free(r);
            r = NULL;
        }
    }
    if (v) (*env)->ReleaseStringUTFChars(env, vad, v);
    (*env)->ReleaseStringUTFChars(env, asr, a);
    return (jlong)(intptr_t)r;
}

// TinyASR returns standard UTF-8, not JNI's modified UTF-8.
JNIEXPORT jbyteArray JNICALL METHOD(decode)(JNIEnv *env, jobject self, jlong handle, jshortArray pcm) {
    Recording *r = (Recording *)(intptr_t)handle;
    const char *events;
    if (pcm) {
        jsize n = (*env)->GetArrayLength(env, pcm);
        float *samples = malloc(sizeof(float) * (size_t)n);
        if (!samples) return NULL;
        jshort *data = (*env)->GetShortArrayElements(env, pcm, NULL);
        if (!data) { free(samples); return NULL; }
        for (jsize i = 0; i < n; ++i) samples[i] = data[i] / 32768.f;
        (*env)->ReleaseShortArrayElements(env, pcm, data, JNI_ABORT);
        events = tinyasr_session_push(r->session, samples, n);
        free(samples);
    } else {
        events = tinyasr_session_finish(r->session);
    }
    if (!events) return NULL;
    jsize size = (jsize)strlen(events);
    jbyteArray result = (*env)->NewByteArray(env, size);
    if (result) (*env)->SetByteArrayRegion(env, result, 0, size, (const jbyte *)events);
    return result;
}

JNIEXPORT void JNICALL METHOD(close)(JNIEnv *env, jobject self, jlong handle) {
    Recording *r = (Recording *)(intptr_t)handle;
    tinyasr_session_free(r->session);
    tinyasr_free(r->models);
    free(r);
}

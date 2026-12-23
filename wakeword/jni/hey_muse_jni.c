/* JNI for com.musenative.wake.HeyMuse over Meta's Hey Muse runner. */
#include <jni.h>

#include "hey_muse_core.h"

#define H(handle) ((hm_t *)(intptr_t)(handle))
#define FN(name) Java_com_musenative_wake_HeyMuse_##name

JNIEXPORT jlong JNICALL FN(create)(JNIEnv *env, jclass cls, jint sensitivity)
{
    (void)env; (void)cls;
    return (jlong)(intptr_t)hm_create((int)sensitivity);
}

JNIEXPORT jint JNICALL FN(feed)(JNIEnv *env, jclass cls, jlong handle, jshortArray pcm, jint length)
{
    (void)cls;
    hm_t *h = H(handle);
    if (h == NULL || pcm == NULL || length <= 0) {
        return 0;
    }
    jsize have = (*env)->GetArrayLength(env, pcm);
    if (length > have) {
        length = have;
    }
    int result = 0;
    jshort buf[1600];   /* copy out in 100 ms pieces: no pinning, no heap */
    for (jint off = 0; off < length;) {
        jint part = length - off > 1600 ? 1600 : length - off;
        (*env)->GetShortArrayRegion(env, pcm, off, part, buf);
        int r = hm_feed(h, (const int16_t *)buf, (size_t)part);
        if (r < 0) {
            return 0;
        }
        result |= r;
        off += part;
    }
    return result;
}

JNIEXPORT jfloat JNICALL FN(lastScore)(JNIEnv *env, jclass cls, jlong handle)
{
    (void)env; (void)cls;
    return H(handle) ? H(handle)->last : 0.0f;
}

JNIEXPORT jfloat JNICALL FN(maxScore)(JNIEnv *env, jclass cls, jlong handle)
{
    (void)env; (void)cls;
    return H(handle) ? H(handle)->max : 0.0f;
}

JNIEXPORT void JNICALL FN(setThreshold)(JNIEnv *env, jclass cls, jlong handle, jfloat t)
{
    (void)env; (void)cls;
    if (H(handle)) {
        H(handle)->threshold = t > 0.0f ? t : 0.0f;
    }
}

JNIEXPORT void JNICALL FN(reset)(JNIEnv *env, jclass cls, jlong handle)
{
    (void)env; (void)cls;
    if (H(handle)) {
        hm_reset(H(handle));
    }
}

JNIEXPORT void JNICALL FN(destroy)(JNIEnv *env, jclass cls, jlong handle)
{
    (void)env; (void)cls;
    if (H(handle)) {
        hm_destroy(H(handle));
    }
}

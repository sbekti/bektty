// JNI wrappers for the Go functions in exports.go, which com.bekti.bektty.session.Tailnet calls.
#include <jni.h>
#include <stdlib.h>

#include "_cgo_export.h"

#define TAILNET(name) Java_com_bekti_bektty_session_Tailnet_##name

// Returns text as a Java string and frees it. NULL stays null.
static jstring take(JNIEnv *env, char *text) {
    if (text == NULL) return NULL;
    jstring result = (*env)->NewStringUTF(env, text);
    free(text);
    return result;
}

JNIEXPORT jboolean JNICALL TAILNET(nativeStart)(JNIEnv *env, jobject self, jstring dir, jstring hostname) {
    const char *dirChars = (*env)->GetStringUTFChars(env, dir, NULL);
    const char *hostnameChars = (*env)->GetStringUTFChars(env, hostname, NULL);
    const int started = bekttyStart((char *)dirChars, (char *)hostnameChars);
    (*env)->ReleaseStringUTFChars(env, dir, dirChars);
    (*env)->ReleaseStringUTFChars(env, hostname, hostnameChars);
    return started ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL TAILNET(nativeStop)(JNIEnv *env, jobject self) { bekttyStop(); }

JNIEXPORT jstring JNICALL TAILNET(nativeStatus)(JNIEnv *env, jobject self) { return take(env, bekttyStatus()); }

JNIEXPORT jstring JNICALL TAILNET(nativeLogin)(JNIEnv *env, jobject self) { return take(env, bekttyLogin()); }

JNIEXPORT jboolean JNICALL TAILNET(nativeSetHostname)(JNIEnv *env, jobject self, jstring hostname) {
    const char *chars = (*env)->GetStringUTFChars(env, hostname, NULL);
    const int changed = bekttySetHostname((char *)chars);
    (*env)->ReleaseStringUTFChars(env, hostname, chars);
    return changed ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL TAILNET(nativeLogout)(JNIEnv *env, jobject self) {
    return bekttyLogout() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL TAILNET(nativeRoutes)(JNIEnv *env, jobject self, jstring address, jstring local) {
    const char *addressChars = (*env)->GetStringUTFChars(env, address, NULL);
    const char *localChars = (*env)->GetStringUTFChars(env, local, NULL);
    const int routed = bekttyRoutes((char *)addressChars, (char *)localChars);
    (*env)->ReleaseStringUTFChars(env, address, addressChars);
    (*env)->ReleaseStringUTFChars(env, local, localChars);
    return routed ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL TAILNET(nativeForward)(JNIEnv *env, jobject self, jstring host, jint port) {
    const char *chars = (*env)->GetStringUTFChars(env, host, NULL);
    const int local = bekttyForward((char *)chars, port);
    (*env)->ReleaseStringUTFChars(env, host, chars);
    return local;
}

JNIEXPORT void JNICALL TAILNET(nativeCloseForward)(JNIEnv *env, jobject self, jint port) {
    bekttyCloseForward(port);
}

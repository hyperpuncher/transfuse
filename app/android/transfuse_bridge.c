#include <jni.h>
#include <pthread.h>
#include <stdint.h>
#include <stddef.h>
#include <string.h>

static JavaVM *g_jvm = NULL;
static jobject g_bridge = NULL;
static jmethodID g_on_action = NULL;
static pthread_mutex_t g_bridge_mu = PTHREAD_MUTEX_INITIALIZER;

static void jni_bind_bridge(JNIEnv *env, jclass cls, jobject bridge) {
    (void)cls;
    pthread_mutex_lock(&g_bridge_mu);
    if (g_bridge) {
        (*env)->DeleteGlobalRef(env, g_bridge);
        g_bridge = NULL;
        g_on_action = NULL;
    }
    if (bridge) {
        g_bridge = (*env)->NewGlobalRef(env, bridge);
        jclass bcls = (*env)->GetObjectClass(env, bridge);
        if (bcls) {
            g_on_action = (*env)->GetMethodID(env, bcls, "onAction", "(I[B)V");
            (*env)->DeleteLocalRef(env, bcls);
        }
    }
    pthread_mutex_unlock(&g_bridge_mu);
}

int32_t transfuse_register_bridge(uint64_t java_vm) {
    JavaVM *vm = (JavaVM *)(uintptr_t)java_vm;
    g_jvm = vm;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass cls = (*env)->FindClass(env, "dev/transfuse/app/HostBridge");
    if (!cls) {
        (*env)->ExceptionClear(env);
        return JNI_OK;
    }
    const JNINativeMethod methods[] = {
        {"nativeBind", "(Ldev/transfuse/app/HostBridge;)V", jni_bind_bridge},
    };
    if ((*env)->RegisterNatives(env, cls, methods, 1) != JNI_OK) {
        (*env)->DeleteLocalRef(env, cls);
        return JNI_ERR;
    }
    (*env)->DeleteLocalRef(env, cls);
    return JNI_OK;
}

void transfuse_emit_action(int32_t code, const uint8_t *data, size_t len) {
    pthread_mutex_lock(&g_bridge_mu);
    JavaVM *vm = g_jvm;
    jobject bridge = g_bridge;
    jmethodID on_action = g_on_action;
    if (!vm || !bridge || !on_action) {
        pthread_mutex_unlock(&g_bridge_mu);
        return;
    }
    JNIEnv *env = NULL;
    bool attached = false;
    jint st = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6);
    if (st == JNI_EDETACHED) {
        if ((*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) {
            pthread_mutex_unlock(&g_bridge_mu);
            return;
        }
        attached = true;
    } else if (st != JNI_OK) {
        pthread_mutex_unlock(&g_bridge_mu);
        return;
    }

    jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
    if (arr) {
        if (len > 0 && data) {
            (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)data);
        }
        (*env)->CallVoidMethod(env, bridge, on_action, (jint)code, arr);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
        (*env)->DeleteLocalRef(env, arr);
    }

    if (attached) {
        (*vm)->DetachCurrentThread(vm);
    }
    pthread_mutex_unlock(&g_bridge_mu);
}

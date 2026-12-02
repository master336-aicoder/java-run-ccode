/*
 * jnidemo.c -- native implementation for com.example.jni.NativeDemo
 *
 * Build on Linux:
 *   gcc -O2 -fPIC -shared -Wall -Wextra -pthread \
 *       -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -Ibuild/include \
 *       -o build/libjnidemo.so jni/native/jnidemo.c
 *
 * Including the javac -h generated header is intentional: the compiler then
 * verifies that every Java_com_example_jni_NativeDemo_* definition matches the
 * signature declared from the Java side.
 */
#include <jni.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "com_example_jni_NativeDemo.h"

static JavaVM   *g_vm          = NULL;  /* process-wide, safe to share */
static jclass    g_clazz       = NULL;  /* GLOBAL ref: usable from any thread */
static jmethodID g_asyncMethod = NULL;  /* jmethodID needs no ref, but its class must stay alive */

/* ------------------------------------------------------------------ *
 * 1. Primitive types: resolved by NAME (short/long JNI symbol name)
 * ------------------------------------------------------------------ */
JNIEXPORT jint JNICALL
Java_com_example_jni_NativeDemo_add(JNIEnv *env, jclass cls, jint a, jint b) {
    (void)env; (void)cls;
    return a + b;
}

/* ------------------------------------------------------------------ *
 * 2. Dynamic registration: the C symbol is NOT Java_xxx
 * ------------------------------------------------------------------ */
static jint impl_multiply(JNIEnv *env, jclass cls, jint a, jint b) {
    (void)env; (void)cls;
    return a * b;
}

/* ------------------------------------------------------------------ *
 * 3. Strings: UTF-16 (jchar) vs Modified UTF-8
 * ------------------------------------------------------------------ */
JNIEXPORT jstring JNICALL
Java_com_example_jni_NativeDemo_reverse(JNIEnv *env, jclass cls, jstring input) {
    (void)cls;
    if (input == NULL) {
        return NULL;
    }
    jsize len = (*env)->GetStringLength(env, input);          /* UTF-16 code units */
    const jchar *chars = (*env)->GetStringChars(env, input, NULL);
    if (chars == NULL) {
        return NULL;                                          /* OOM: pending exception */
    }
    jchar *buf = (jchar *)malloc(sizeof(jchar) * (size_t)(len > 0 ? len : 1));
    if (buf == NULL) {
        (*env)->ReleaseStringChars(env, input, chars);
        return NULL;
    }
    for (jsize i = 0; i < len; ++i) {
        buf[i] = chars[len - 1 - i];                          /* reverses code units */
    }
    (*env)->ReleaseStringChars(env, input, chars);
    jstring result = (*env)->NewString(env, buf, len);
    free(buf);
    return result;
}

JNIEXPORT jstring JNICALL
Java_com_example_jni_NativeDemo_stringInfo(JNIEnv *env, jclass cls, jstring input) {
    (void)cls;
    jsize u16 = (*env)->GetStringLength(env, input);
    jsize m8  = (*env)->GetStringUTFLength(env, input);
    char buf[256];
    snprintf(buf, sizeof(buf),
             "GetStringLength=%d (UTF-16 units), GetStringUTFLength=%d "
             "(modified UTF-8 bytes), sizeof(jchar)=%zu",
             (int)u16, (int)m8, sizeof(jchar));
    return (*env)->NewStringUTF(env, buf);                  /* ASCII only -> valid Modified UTF-8 */
}

/* ------------------------------------------------------------------ *
 * 4. Arrays: pin-or-copy, critical section, direct buffer
 * ------------------------------------------------------------------ */
JNIEXPORT jlong JNICALL
Java_com_example_jni_NativeDemo_sumArray(JNIEnv *env, jclass cls, jintArray arr) {
    (void)cls;
    if (arr == NULL) {
        return 0;
    }
    jsize n = (*env)->GetArrayLength(env, arr);
    jint *elems = (*env)->GetIntArrayElements(env, arr, NULL);
    if (elems == NULL) {
        return 0;
    }
    jlong sum = 0;
    for (jsize i = 0; i < n; ++i) {
        sum += elems[i];
    }
    (*env)->ReleaseIntArrayElements(env, arr, elems, JNI_ABORT); /* read-only: do NOT copy back */
    return sum;
}

JNIEXPORT void JNICALL
Java_com_example_jni_NativeDemo_scaleArray(JNIEnv *env, jclass cls,
                                           jintArray arr, jint factor) {
    (void)cls;
    if (arr == NULL) {
        return;
    }
    jsize n = (*env)->GetArrayLength(env, arr);
    jint *elems = (*env)->GetIntArrayElements(env, arr, NULL);
    if (elems == NULL) {
        return;
    }
    for (jsize i = 0; i < n; ++i) {
        elems[i] *= factor;
    }
    (*env)->ReleaseIntArrayElements(env, arr, elems, 0);     /* 0 = commit changes to Java */
}

JNIEXPORT jlong JNICALL
Java_com_example_jni_NativeDemo_sumArrayCritical(JNIEnv *env, jclass cls, jintArray arr) {
    (void)cls;
    if (arr == NULL) {
        return 0;
    }
    jsize n = (*env)->GetArrayLength(env, arr);
    jint *p = (jint *)(*env)->GetPrimitiveArrayCritical(env, arr, NULL);
    if (p == NULL) {
        return 0;
    }
    jlong sum = 0;
    /* Between Get/Release...Critical you must NOT call other JNI functions,
       perform blocking I/O, or run long loops: GC may be stalled. */
    for (jsize i = 0; i < n; ++i) {
        sum += p[i];
    }
    (*env)->ReleasePrimitiveArrayCritical(env, arr, p, JNI_ABORT);
    return sum;
}

JNIEXPORT jlong JNICALL
Java_com_example_jni_NativeDemo_sumDirectBuffer(JNIEnv *env, jclass cls,
                                                jobject buf, jint count) {
    (void)cls;
    int *p = (int *)(*env)->GetDirectBufferAddress(env, buf);
    if (p == NULL) {
        return -1;                                            /* not a direct buffer */
    }
    jlong sum = 0;
    for (int i = 0; i < count; ++i) {
        sum += p[i];
    }
    return sum;
}

/* ------------------------------------------------------------------ *
 * 5. Environment introspection
 * ------------------------------------------------------------------ */
JNIEXPORT jstring JNICALL
Java_com_example_jni_NativeDemo_libraryInfo(JNIEnv *env, jclass cls) {
    (void)cls;
    char buf[512];
    snprintf(buf, sizeof(buf),
             "GetVersion=0x%08x, sizeof(void*)=%zu, sizeof(jint)=%zu, "
             "sizeof(jlong)=%zu, sizeof(jobject)=%zu, sizeof(JNIEnv*)=%zu",
             (unsigned)(*env)->GetVersion(env),
             sizeof(void *), sizeof(jint), sizeof(jlong),
             sizeof(jobject), sizeof(JNIEnv *));
    return (*env)->NewStringUTF(env, buf);
}

/* ------------------------------------------------------------------ *
 * 6. Instance native method: 2nd argument is jobject, not jclass
 * ------------------------------------------------------------------ */
JNIEXPORT jint JNICALL
Java_com_example_jni_NativeDemo_bumpAndGet(JNIEnv *env, jobject self) {
    jclass cls = (*env)->GetObjectClass(env, self);
    jfieldID fid = (*env)->GetFieldID(env, cls, "counter", "I");
    if (fid == NULL) {
        (*env)->DeleteLocalRef(env, cls);
        return -1;                                            /* NoSuchFieldError pending */
    }
    jint v = (*env)->GetIntField(env, self, fid);
    v += 1;
    (*env)->SetIntField(env, self, fid, v);
    (*env)->DeleteLocalRef(env, cls);
    return v;
}

/* ------------------------------------------------------------------ *
 * 7. C -> Java callback (CallIntMethod)
 * ------------------------------------------------------------------ */
JNIEXPORT jint JNICALL
Java_com_example_jni_NativeDemo_triggerCallback(JNIEnv *env, jobject self,
                                                jstring message, jint value) {
    jclass cls = (*env)->GetObjectClass(env, self);
    jmethodID mid = (*env)->GetMethodID(env, cls, "onNativeEvent",
                                        "(Ljava/lang/String;I)I");
    if (mid == NULL) {
        (*env)->DeleteLocalRef(env, cls);
        return -1;
    }
    jint r = (*env)->CallIntMethod(env, self, mid, message, value);
    jboolean pending = (*env)->ExceptionCheck(env);
    (*env)->DeleteLocalRef(env, cls);   /* DeleteLocalRef is allowed with a pending exception */
    if (pending) {
        return -1;                      /* propagate the Java exception, do not swallow it */
    }
    return r + 1;
}

/* ------------------------------------------------------------------ *
 * 8. C throws a Java exception
 * ------------------------------------------------------------------ */
JNIEXPORT void JNICALL
Java_com_example_jni_NativeDemo_raiseIllegalArgument(JNIEnv *env, jclass cls,
                                                     jstring message) {
    (void)cls;
    jclass ex = (*env)->FindClass(env, "java/lang/IllegalArgumentException");
    if (ex == NULL) {
        return;
    }
    const char *msg = (message != NULL)
            ? (*env)->GetStringUTFChars(env, message, NULL) : NULL;
    char buf[512];
    snprintf(buf, sizeof(buf), "C 层主动抛出: %s", (msg != NULL) ? msg : "(null)");
    if (msg != NULL) {
        (*env)->ReleaseStringUTFChars(env, message, msg);
    }
    (*env)->ThrowNew(env, ex, buf);   /* exception becomes PENDING; native must return */
    (*env)->DeleteLocalRef(env, ex);
}

/* ------------------------------------------------------------------ *
 * 9. A real OS thread attaches to the JVM with AttachCurrentThread.
 *    It uses the global class ref cached in JNI_OnLoad, because FindClass
 *    on a native thread would use the bootstrap loader and fail to find
 *    an application class.
 * ------------------------------------------------------------------ */
typedef struct {
    JavaVM *vm;
    jobject target;                 /* GLOBAL ref to the Java object */
} AsyncCtx;

static void *async_thread(void *arg) {
    AsyncCtx *ctx = (AsyncCtx *)arg;
    JNIEnv *env = NULL;

    JavaVMAttachArgs attachArgs;
    attachArgs.version = JNI_VERSION_1_8;
    attachArgs.name    = (char *)"jni-demo-native-thread";
    attachArgs.group   = NULL;

    if ((*ctx->vm)->AttachCurrentThread(ctx->vm, (void **)&env, &attachArgs) != JNI_OK) {
        free(ctx);
        return NULL;
    }

    jstring name = (*env)->NewStringUTF(env, attachArgs.name);
    (*env)->CallVoidMethod(env, ctx->target, g_asyncMethod, name);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
    }
    (*env)->DeleteLocalRef(env, name);
    (*env)->DeleteGlobalRef(env, ctx->target);
    (*ctx->vm)->DetachCurrentThread(ctx->vm);
    free(ctx);
    return NULL;
}

JNIEXPORT void JNICALL
Java_com_example_jni_NativeDemo_startNativeThread(JNIEnv *env, jobject self) {
    AsyncCtx *ctx = (AsyncCtx *)malloc(sizeof(AsyncCtx));
    if (ctx == NULL) {
        return;
    }
    (*env)->GetJavaVM(env, &ctx->vm);
    ctx->target = (*env)->NewGlobalRef(env, self);  /* local refs do NOT survive across threads */
    pthread_t tid;
    if (pthread_create(&tid, NULL, async_thread, ctx) == 0) {
        pthread_detach(tid);
    } else {
        (*env)->DeleteGlobalRef(env, ctx->target);
        free(ctx);
    }
}

/* ------------------------------------------------------------------ *
 * 10. JNI_OnLoad / JNI_OnUnload: version negotiation + dynamic registration
 * ------------------------------------------------------------------ */
static JNINativeMethod dynamicMethods[] = {
        { "registeredMultiply", "(II)I", (void *)impl_multiply }
};

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_vm = vm;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_8) != JNI_OK) {
        return JNI_ERR;
    }

    /* JNI_OnLoad runs inside System.loadLibrary, so FindClass uses the
       class loader of the class that loaded the library. */
    jclass local = (*env)->FindClass(env, "com/example/jni/NativeDemo");
    if (local == NULL) {
        return JNI_ERR;
    }
    g_clazz = (jclass)(*env)->NewGlobalRef(env, local);
    (*env)->DeleteLocalRef(env, local);
    if (g_clazz == NULL) {
        return JNI_ERR;
    }

    g_asyncMethod = (*env)->GetMethodID(env, g_clazz, "onAsyncDone",
                                        "(Ljava/lang/String;)V");
    if (g_asyncMethod == NULL) {
        return JNI_ERR;
    }

    if ((*env)->RegisterNatives(env, g_clazz, dynamicMethods,
                                (jint)(sizeof(dynamicMethods) / sizeof(dynamicMethods[0])))
        != JNI_OK) {
        return JNI_ERR;
    }
    fprintf(stdout, "[C] JNI_OnLoad: RegisterNatives OK, global class ref cached\n");
    return JNI_VERSION_1_8;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *vm, void *reserved) {
    (void)reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_8) == JNI_OK && g_clazz != NULL) {
        (*env)->DeleteGlobalRef(env, g_clazz);
        g_clazz = NULL;
    }
    fprintf(stdout, "[C] JNI_OnUnload: global refs released\n");
}

/* ------------------------------------------------------------------ *
 * 11. Plain C ABI export (no JNIEnv at all).
 *     The very same .so can be called by JNI, by JNA, and by Panama FFM.
 * ------------------------------------------------------------------ */
int c_add(int a, int b) {
    return a + b;
}

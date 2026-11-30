/*
 * TideBox native guest runtime - JNI 契约
 *
 * libtide_guest.so 对外接口。库不可用或客体产物缺失时明确失败，
 * 绝不静默"假装已启动"（这是与糊弄式实现的分界线）。
 */
#ifndef TIDE_GUEST_H
#define TIDE_GUEST_H

#include <jni.h>

#ifdef __cplusplus
extern "C" {
#endif

JNIEXPORT jboolean JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_binderReady(JNIEnv *env, jclass cls, jstring instanceDir);

JNIEXPORT jboolean JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_startServer(
        JNIEnv *env, jclass cls,
        jstring instanceDir, jstring systemRoot, jstring propertyFile,
        jstring linkerConfig, jstring gpuSocket, jstring inputSocket);

JNIEXPORT jboolean JNICALL Java_com_tidebox_vm_nativeapi_TideNative_serverAlive(JNIEnv *env, jclass cls);
JNIEXPORT jstring  JNICALL Java_com_tidebox_vm_nativeapi_TideNative_diagnostics(JNIEnv *env, jclass cls);
JNIEXPORT void     JNICALL Java_com_tidebox_vm_nativeapi_TideNative_stopServer(JNIEnv *env, jclass cls);

/* 阶段 5-8 的真实数据回报，供 Kotlin 层据实展示 */
JNIEXPORT jint     JNICALL Java_com_tidebox_vm_nativeapi_TideNative_serviceCount(JNIEnv *env, jclass cls);
JNIEXPORT jstring  JNICALL Java_com_tidebox_vm_nativeapi_TideNative_serviceList(JNIEnv *env, jclass cls);
JNIEXPORT jlong    JNICALL Java_com_tidebox_vm_nativeapi_TideNative_frameSeq(JNIEnv *env, jclass cls);
JNIEXPORT jboolean JNICALL Java_com_tidebox_vm_nativeapi_TideNative_injectTouch(
        JNIEnv *env, jclass cls, jint type, jint x, jint y, jint pointerId);
JNIEXPORT jstring  JNICALL Java_com_tidebox_vm_nativeapi_TideNative_deviceBridges(JNIEnv *env, jclass cls);

#ifdef __cplusplus
}
#endif
#endif /* TIDE_GUEST_H */

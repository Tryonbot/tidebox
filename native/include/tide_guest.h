/*
 * TideBox native guest runtime - JNI 契约
 *
 * 这是私有运行时的原理级骨架：实例内 Binder 域、私有 property、
 * system_server 拉起、图形/输入 socket 桥的接口定义。
 *
 * 注意：完整的 Android 用户空间需要 AOSP 源码环境编译 bionic/ART/framework。
 * 本骨架用 NDK 可编译，验证通信协议与生命周期；真机跑通需接入 AOSP 产物。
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

JNIEXPORT jboolean JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_serverAlive(JNIEnv *env, jclass cls);

JNIEXPORT jstring JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_diagnostics(JNIEnv *env, jclass cls);

JNIEXPORT void JNICALL
Java_com_tidebox_vm_nativeapi_TideNative_stopServer(JNIEnv *env, jclass cls);

#ifdef __cplusplus
}
#endif

#endif /* TIDE_GUEST_H */

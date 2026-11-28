package com.tidebox.vm.nativeapi

/**
 * TideBox native 运行层的 JNI 契约。
 *
 * 对应 native/ 目录用 NDK/AOSP 头编译出的 libtide_guest.so。
 * 这里只声明接口与错误语义；库不可用时明确报错，绝不静默"假装已启动"。
 */
object TideNative {
    private var loaded = false
    private var loadError: String? = null

    init {
        try {
            System.loadLibrary("tide_guest")
            loaded = true
        } catch (t: Throwable) {
            loadError = t.message ?: t.javaClass.simpleName
        }
    }

    val available: Boolean get() = loaded
    fun unavailableReason(): String =
        loadError ?: "libtide_guest.so 未打包进当前 APK（需在 AOSP/NDK 环境编译 native 层）"

    /** 实例内私有 Binder 域是否建立。 */
    external fun binderReady(instanceDir: String): Boolean

    /** 启动客体 system_server；返回是否成功拉起。 */
    external fun startServer(
        instanceDir: String,
        systemRoot: String,
        propertyFile: String,
        linkerConfig: String,
        gpuSocket: String,
        inputSocket: String,
    ): Boolean

    /** 客体是否仍在运行。 */
    external fun serverAlive(): Boolean

    /** 采集客体运行日志（诊断用）。 */
    external fun diagnostics(): String

    /** 请求停止客体。 */
    external fun stopServer()
}

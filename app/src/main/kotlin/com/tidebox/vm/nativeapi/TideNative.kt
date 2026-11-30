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

    /** 私有 Binder 域已注册的服务数量（阶段 5 真实数据）。 */
    external fun serviceCount(): Int

    /** 私有 Binder 服务列表（阶段 5 真实数据）。 */
    external fun serviceList(): String

    /** 客体送来的最新帧序号；0 表示尚无真实帧（阶段 7 据实回报）。 */
    external fun frameSeq(): Long

    /** 注入触摸事件；需客体 InputDispatcher 已连入 input 通道。 */
    external fun injectTouch(type: Int, x: Int, y: Int, pointerId: Int): Boolean

    /** 设备桥端点状态（阶段 8 真实数据）。 */
    external fun deviceBridges(): String
}

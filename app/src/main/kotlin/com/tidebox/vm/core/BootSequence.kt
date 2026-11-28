package com.tidebox.vm.core

/**
 * 私有运行时的启动序列。
 *
 * 这是 TideBox 自己定义的阶段模型：每一步都独立可验收，
 * 不靠"文件存在"冒充"系统跑起来了"。native 实现按序推进，UI 按序展示。
 */
object BootSequence {
    data class Stage(val index: Int, val code: String, val title: String, val detail: String)

    val STAGES: List<Stage> = listOf(
        Stage(1, "ingest", "ROM 入库", "校验清单 schema 与关键系统文件"),
        Stage(2, "unpack", "恢复系统树", "解包到私有目录并逐文件回读 SHA-256"),
        Stage(3, "property", "私有属性", "按序装载属性，客体覆盖值最后写入"),
        Stage(4, "linker", "linker 命名空间", "客体库优先，Bionic/图形/媒体兼容库前置"),
        Stage(5, "binder", "私有 Binder", "隔离宿主 servicemanager，建立实例内 Binder 域"),
        Stage(6, "server", "SystemServer", "拉起客体系统服务进程"),
        Stage(7, "surface", "合成与桌面", "SurfaceFlinger 出画，输入通道回灌"),
        Stage(8, "devices", "设备桥", "网络/音频/传感器/电池代理"),
    )

    fun titleOf(code: String): String = STAGES.firstOrNull { it.code == code }?.title ?: code

    /** native 上报的阶段码 -> 已完成到第几步。 */
    fun completedCount(codes: Set<String>): Int = STAGES.count { it.code in codes }
}

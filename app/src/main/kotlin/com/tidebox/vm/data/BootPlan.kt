package com.tidebox.vm.data

/**
 * 启动计划：照 VerseBox 的私有运行时链路切阶段。
 * 每一步都独立可验收，不靠"文件存在"冒充"跑起来了"。
 */
object BootPlan {

    data class Stage(val index: Int, val name: String, val detail: String, val done: Boolean)

    fun stages(p: RomPackage): List<Stage> = listOf(
        Stage(1, "ROM 入库", "系统文件 " + p.systemFileCount + " · APK " + p.apkCount, p.state == RomPackage.STATE_READY),
        Stage(
            2,
            "恢复系统树",
            if (p.restored) {
                "已恢复 " + p.restoredFiles + " 个文件 · SHA-256 通过 " + p.verifiedFiles + " · " + p.restoreSeconds + " 秒"
            } else {
                "把 system 树解到私有目录并逐文件回读校验（待执行）"
            },
            p.restored,
        ),
        Stage(3, "私有属性", "按 Android 属性顺序合并，客体覆盖值最后写", false),
        Stage(4, "linker 命名空间", "客体 lib 优先，Bionic/图形/媒体兼容库前置", false),
        Stage(5, "私有 Binder", "自建 Binder 域，不碰宿主 servicemanager", false),
        Stage(6, "SystemServer", "app_process64 起系统服务", false),
        Stage(7, "合成与桌面", "SurfaceFlinger + 宿主 SurfaceView + 触摸通道", false),
        Stage(8, "设备桥", "网络/音频/传感器/电池", false),
    )

    fun nextStep(p: RomPackage): String = when {
        p.state != RomPackage.STATE_READY -> "这个包缺关键系统文件（framework 或 system/bin 不全），先换个完整的 ROM 包"
        !p.restored -> "包体检通过，下一步做恢复层：把系统树解到私有目录"
        p.verifiedFiles < p.restoredFiles -> "恢复完成但有文件校验不一致，建议重新恢复一次"
        else -> "系统树已就位，下一步接私有属性与 linker 命名空间"
    }
}

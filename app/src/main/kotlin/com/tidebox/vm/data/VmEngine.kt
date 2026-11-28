package com.tidebox.vm.data

import android.content.Context

/**
 * 虚拟机执行层入口。
 *
 * 目前只是骨架：先把导航、清单、镜像管理打通，真正拉起系统的部分（GSI 走 QEMU/proot 一类的
 * 用户态方案）在后续版本接进来。所有调用方都从这里走，避免以后换实现要改 UI。
 */
object VmEngine {

    sealed interface Status {
        data object Idle : Status
        data class Preparing(val message: String) : Status
        data class Running(val console: String) : Status
        data class Failed(val reason: String) : Status
    }

    /** 检查这台机器能不能跑起来：镜像是否就位、内核是否支持。 */
    fun preflight(context: Context, profile: VmProfile): Result<Unit> {
        if (profile.imagePath.isBlank()) {
            return Result.failure(IllegalStateException("还没有系统镜像，先在应用里下载或选择本地镜像"))
        }
        val image = java.io.File(profile.imagePath)
        if (!image.exists() || image.length() == 0L) {
            return Result.failure(IllegalStateException("镜像文件不可读：${profile.imagePath}"))
        }
        return Result.success(Unit)
    }

    /** TODO 下一版：接入执行层，启动后返回控制台句柄。 */
    fun start(context: Context, profile: VmProfile): Result<Status> =
        preflight(context, profile).map { Status.Preparing("执行层尚未接入") }
}

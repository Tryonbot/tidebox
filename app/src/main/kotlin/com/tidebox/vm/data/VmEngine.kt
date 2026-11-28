package com.tidebox.vm.data

import java.io.File
import org.json.JSONObject

/**
 * 实例准备与启动前校验。
 * 这一版负责：镜像体检、实例目录与设备参数落盘。
 * 真正的虚拟化执行（无 root 下用 QEMU 用户态）在下一里程碑接入。
 */
object VmEngine {

    data class Status(val ok: Boolean, val label: String, val detail: String)

    fun preflight(profile: VmProfile): Status {
        if (profile.imagePath.isBlank()) {
            return Status(false, "没有镜像", "先选一个系统镜像文件")
        }
        val image = File(profile.imagePath)
        if (!image.exists()) return Status(false, "镜像丢失", "找不到 " + image.name)
        if (!image.canRead()) return Status(false, "无法读取", "没有读取权限")
        if (image.length() < 64L * 1024 * 1024) {
            return Status(false, "镜像太小", "只有 " + mb(image.length()) + "，不像完整系统镜像")
        }
        return Status(true, "校验通过", image.name + " · " + mb(image.length()))
    }

    fun start(profile: VmProfile, store: ImageStore): Status {
        val check = preflight(profile)
        if (!check.ok) return check

        val dir = store.instanceDir(profile.id)
        val config = JSONObject().apply {
            put("id", profile.id)
            put("name", profile.name)
            put("image", profile.imagePath)
            put("imageBytes", profile.imageBytes)
            put("cpuCores", profile.cpuCores)
            put("memoryMb", profile.memoryMb)
            put("width", profile.width)
            put("height", profile.height)
            put("dpi", profile.dpi)
            put("accel", "tcg")
            put("createdAt", System.currentTimeMillis())
        }
        File(dir, "instance.json").writeText(config.toString(2))
        File(dir, "data").mkdirs()

        return Status(true, "已准备", "实例参数已写入，执行层接入中")
    }

    private fun mb(bytes: Long): String =
        if (bytes >= 1024L * 1024 * 1024) String.format("%.2f GB", bytes / 1024.0 / 1024 / 1024)
        else String.format("%d MB", bytes / 1024 / 1024)
}

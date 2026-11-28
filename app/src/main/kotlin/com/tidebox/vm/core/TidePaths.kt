package com.tidebox.vm.core

import android.content.Context
import java.io.File

/**
 * TideBox 私有运行时的目录约定。
 *
 * 所有状态都落在应用自己的 filesDir 下，不触碰宿主系统分区、不需要 root。
 * 每台虚拟机一个实例 id，实例之间不共享 rootfs / socket / 状态根。
 */
object TidePaths {
    const val MANIFEST_ENTRY = "tidebox_manifest.json"
    const val SCHEMA = "tidebox-rom/1"

    fun romsRoot(ctx: Context): File = File(ctx.filesDir, "roms").apply { mkdirs() }

    fun romDir(ctx: Context, romId: String): File = File(romsRoot(ctx), safe(romId)).apply { mkdirs() }

    /** 解包后的系统树根（system-as-root 的内容）。 */
    fun systemRoot(ctx: Context, romId: String): File = File(romDir(ctx, romId), "system")

    /** 客体私有属性文件。 */
    fun guestProperties(ctx: Context, instanceId: String): File =
        File(instanceDir(ctx, instanceId), "guest.prop")

    /** linker 命名空间配置。 */
    fun linkerConfig(ctx: Context, instanceId: String): File =
        File(instanceDir(ctx, instanceId), "ld.config.txt")

    fun instanceDir(ctx: Context, instanceId: String): File = File(ctx.filesDir, "instances/${safe(instanceId)}").apply { mkdirs() }

    /** 与 native 层通信的 Unix socket 都放在实例目录里。 */
    fun socket(ctx: Context, instanceId: String, name: String): File =
        File(instanceDir(ctx, instanceId), "$name.sock")

    /** 把 id 收敛成安全的目录名，防止 path traversal。 */
    private fun safe(id: String): String = id.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "default" }
}

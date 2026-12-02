package com.tidebox.vm.data

import android.content.Context
import com.tidebox.vm.core.TidePaths
import java.io.File

/**
 * 已导入 ROM 的持久化登记表。
 *
 * 背景：App 的 UI 状态（Compose remember）与 SAF 的 Uri 读授权都是进程内/
 * 一次性的。Activity 重建、切后台被回收、覆盖安装 APK 后，内存里的 manifest
 * 与 pickedUri 都会丢失——表现就是"导入一次后第二次启动 ROM 就没了"。
 *
 * 解法：把清单原始 JSON 落盘到 filesDir/roms/<id>/manifest.json（不可变，
 * 与系统树同生命周期）。启动时扫描该目录恢复清单，不依赖内存或 Uri。
 * 系统树是否已解包可直接从磁盘判断，恢复后无需重新导入 1.4G 的 zip。
 */
object RomRegistry {
    const val MANIFEST_FILE = "manifest.json"

    /** 导入成功后调用：把清单持久化到该 ROM 的目录。 */
    fun persist(ctx: Context, manifest: RomManifest, rawJson: String): File {
        val dir = TidePaths.romDir(ctx, manifest.id)
        val f = File(dir, MANIFEST_FILE)
        f.writeText(rawJson, Charsets.UTF_8)
        return f
    }

    data class Entry(
        val manifest: RomManifest,
        val unpacked: Boolean,
    )

    /** 从磁盘恢复所有已导入 ROM；坏清单跳过，不影响其它 ROM。 */
    fun load(ctx: Context): List<Entry> {
        val root = TidePaths.romsRoot(ctx)
        val out = ArrayList<Entry>()
        val dirs = root.listFiles()?.filter { it.isDirectory } ?: return out
        for (dir in dirs.sortedBy { it.name }) {
            val f = File(dir, MANIFEST_FILE)
            if (!f.isFile) continue
            try {
                val manifest = RomManifest.parse(f.readText(Charsets.UTF_8))
                if (!manifest.runnable) continue
                val sysRoot = File(dir, "system")
                val unpacked = sysRoot.isDirectory && (sysRoot.list()?.isNotEmpty() == true)
                out += Entry(manifest, unpacked)
            } catch (_: Throwable) {
                // 单个清单损坏不影响其它 ROM
            }
        }
        return out
    }

    /** 是否已有系统树落盘（恢复后决定能否直接启动）。 */
    fun isUnpacked(ctx: Context, romId: String): Boolean {
        val root = TidePaths.systemRoot(ctx, romId)
        return root.isDirectory && (root.list()?.isNotEmpty() == true)
    }
}

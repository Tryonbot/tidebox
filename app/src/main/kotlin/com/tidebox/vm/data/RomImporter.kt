package com.tidebox.vm.data

import android.net.Uri
import java.io.BufferedInputStream
import java.util.zip.ZipInputStream

/**
 * ROM 包入库与体检。
 * M1 只做只读扫描：不落盘、不占存储，先回答"这个包能不能跑"。
 */
class RomImporter(private val store: RomStore) {

    fun scan(uri: Uri, archiveName: String, log: (String) -> Unit): RomPackage {
        var fileCount = 0
        var systemFiles = 0
        var apks = 0
        var hasFramework = false
        var hasArt = false
        var hasBin = false
        var total = 0L

        store.resolver().openInputStream(uri).use { raw ->
            requireNotNull(raw) { "读不到选中的文件" }
            val input = BufferedInputStream(raw)
            val head = ByteArray(4)
            input.mark(8)
            val read = input.read(head)
            input.reset()
            val isZip = read == 4 && head[0] == 0x50.toByte() && head[1] == 0x4B.toByte()
            if (!isZip) {
                throw IllegalStateException("这不是 ROM 包。Tide Box 不做镜像开机，需要在电脑上把 system.img 拆成系统文件树再打包。")
            }

            ZipInputStream(input).use { zip ->
                var e = zip.nextEntry
                while (e != null) {
                    val n = e.name.replace('\\', '/')
                    if (!e.isDirectory) {
                        fileCount++
                        if (e.size > 0) total += e.size
                        val lower = n.lowercase()
                        if (lower.startsWith("system/") || lower.contains("/system/")) systemFiles++
                        if (lower.endsWith(".apk")) apks++
                        if (lower.endsWith("framework.jar") || lower.endsWith("framework-res.apk")) hasFramework = true
                        if (lower.contains("boot.art") || lower.contains("core-oj.jar") || lower.endsWith("dalvikvm64")) hasArt = true
                        if (lower.contains("system/bin/")) hasBin = true
                    }
                    zip.closeEntry()
                    e = zip.nextEntry
                }
            }
        }

        log("扫描完成：文件 " + fileCount + " 个 · 系统文件 " + systemFiles + " 个 · 系统 APK " + apks + " 个")
        val ready = systemFiles >= 200 && apks >= 10 && hasFramework && hasBin
        return RomPackage(
            name = archiveName.substringBeforeLast('.').ifBlank { "Android 系统包" },
            archiveName = archiveName,
            rootPath = "",
            totalBytes = total,
            fileCount = fileCount,
            systemFileCount = systemFiles,
            apkCount = apks,
            hasFramework = hasFramework,
            hasArt = hasArt,
            hasBin = hasBin,
            state = if (ready) RomPackage.STATE_READY else RomPackage.STATE_PARTIAL,
        )
    }
}

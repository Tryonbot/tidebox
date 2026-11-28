package com.tidebox.vm.data

import org.json.JSONObject

/**
 * 一个可运行的 ROM 包：Android 系统文件树 + 清单。
 * 不是磁盘镜像——Tide Box 走私有运行时路线，不做 QEMU。
 */
data class RomPackage(
    val id: String = "rom",
    val name: String = "Android 系统包",
    val archiveName: String = "",
    val rootPath: String = "",
    val totalBytes: Long = 0L,
    val fileCount: Int = 0,
    val systemFileCount: Int = 0,
    val apkCount: Int = 0,
    val hasFramework: Boolean = false,
    val hasArt: Boolean = false,
    val hasBin: Boolean = false,
    val state: String = STATE_EMPTY,
    val restored: Boolean = false,
    val restoredFiles: Int = 0,
    val verifiedFiles: Int = 0,
    val restoreRoot: String = "",
    val restoreSeconds: Long = 0L,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("archiveName", archiveName)
        put("rootPath", rootPath)
        put("totalBytes", totalBytes)
        put("fileCount", fileCount)
        put("systemFileCount", systemFileCount)
        put("apkCount", apkCount)
        put("hasFramework", hasFramework)
        put("hasArt", hasArt)
        put("hasBin", hasBin)
        put("state", state)
        put("restored", restored)
        put("restoredFiles", restoredFiles)
        put("verifiedFiles", verifiedFiles)
        put("restoreRoot", restoreRoot)
        put("restoreSeconds", restoreSeconds)
    }

    companion object {
        const val STATE_EMPTY = "empty"
        const val STATE_PARTIAL = "partial"
        const val STATE_READY = "ready"

        fun fromJson(o: JSONObject): RomPackage = RomPackage(
            id = o.optString("id", "rom"),
            name = o.optString("name", "Android 系统包"),
            archiveName = o.optString("archiveName", ""),
            rootPath = o.optString("rootPath", ""),
            totalBytes = o.optLong("totalBytes", 0L),
            fileCount = o.optInt("fileCount", 0),
            systemFileCount = o.optInt("systemFileCount", 0),
            apkCount = o.optInt("apkCount", 0),
            hasFramework = o.optBoolean("hasFramework", false),
            hasArt = o.optBoolean("hasArt", false),
            hasBin = o.optBoolean("hasBin", false),
            state = o.optString("state", STATE_EMPTY),
            restored = o.optBoolean("restored", false),
            restoredFiles = o.optInt("restoredFiles", 0),
            verifiedFiles = o.optInt("verifiedFiles", 0),
            restoreRoot = o.optString("restoreRoot", ""),
            restoreSeconds = o.optLong("restoreSeconds", 0L),
        )
    }
}

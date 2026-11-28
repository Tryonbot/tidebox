package com.tidebox.vm.data

import android.net.Uri
import android.os.StatFs
import android.system.Os
import java.io.BufferedInputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * M2 恢复层：把 ROM 包里的系统树还原到私有目录，并逐文件回读 SHA-256 校验。
 * 只写自己的 filesDir/roms/<id>，不碰宿主系统分区，不需要 root。
 */
class RomRestorer(private val store: RomStore) {

    data class Result(
        val rootPath: String,
        val files: Int,
        val bytes: Long,
        val verified: Int,
        val mismatched: Int,
        val elapsedMs: Long,
    )

    fun restore(uri: Uri, pkg: RomPackage, progress: (String) -> Unit): Result {
        val started = System.currentTimeMillis()
        val romId = pkg.id.ifBlank { "android17-arm64" }
        val romDir = store.romDir(romId)
        val root = File(romDir, "system")
        if (root.exists()) root.deleteRecursively()
        root.mkdirs()

        val free = StatFs(romDir.absolutePath).availableBytes
        if (pkg.totalBytes > 0 && free < pkg.totalBytes + 256L * 1024 * 1024) {
            throw IllegalStateException(
                "空间不够：需要约 " + (pkg.totalBytes / 1048576) + " MB，当前可用 " + (free / 1048576) + " MB",
            )
        }
        progress("目标目录：" + root.absolutePath + " · 可用 " + (free / 1048576) + " MB")

        val digests = HashMap<String, String>(4096)
        var files = 0
        var bytes = 0L
        var lastReport = 0L

        store.resolver().openInputStream(uri).use { raw ->
            requireNotNull(raw) { "读不到 ROM 包" }
            ZipInputStream(BufferedInputStream(raw, 256 * 1024)).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val rel = normalize(entry.name)
                        if (rel != null) {
                            val out = File(root, rel)
                            out.parentFile?.mkdirs()
                            val md = MessageDigest.getInstance("SHA-256")
                            out.outputStream().buffered(256 * 1024).use { os ->
                                val buf = ByteArray(256 * 1024)
                                while (true) {
                                    val n = zip.read(buf)
                                    if (n <= 0) break
                                    os.write(buf, 0, n)
                                    md.update(buf, 0, n)
                                    bytes += n
                                }
                            }
                            applyMode(rel, out)
                            digests[rel] = hex(md.digest())
                            files++
                            if (files % 200 == 0 || bytes - lastReport > 200L * 1024 * 1024) {
                                lastReport = bytes
                                progress("已解出 " + files + " 个文件 · " + (bytes / 1048576) + " MB · " + rel.takeLast(44))
                            }
                        }
                    }
                    zip.closeEntry()
                    entry = zip.nextEntry
                }
            }
        }
        progress("解包完成：" + files + " 个文件 · " + (bytes / 1048576) + " MB，开始逐文件回读校验")

        var verified = 0
        var mismatched = 0
        var checked = 0
        root.walkTopDown().forEach { f ->
            if (f.isFile) {
                val rel = f.relativeTo(root).path.replace(File.separatorChar, '/')
                val expect = digests[rel]
                if (expect != null && expect == sha256(f)) verified++ else mismatched++
                checked++
                if (checked % 500 == 0) progress("校验 " + checked + " / " + files)
            }
        }

        val elapsed = System.currentTimeMillis() - started
        progress(
            "恢复完成：文件 " + files + " · 校验通过 " + verified + " · 不一致 " + mismatched +
                " · 耗时 " + (elapsed / 1000) + " 秒",
        )
        return Result(root.absolutePath, files, bytes, verified, mismatched, elapsed)
    }

    private fun normalize(name: String): String? {
        var rel = name.replace('\\', '/')
        if (rel.startsWith("/")) rel = rel.substring(1)
        if (rel.startsWith("system/")) rel = rel.substring("system/".length)
        if (rel.isBlank() || rel.endsWith("/") || rel == "manifest.json") return null
        if (rel.contains("..")) return null
        return rel
    }

    private fun applyMode(rel: String, f: File) {
        val exec = rel.startsWith("bin/") || rel.startsWith("xbin/") || rel.startsWith("sbin/")
        try {
            Os.chmod(f.absolutePath, if (exec) 493 else 420)
        } catch (t: Throwable) {
            // 个别路径不支持权限位，忽略
        }
    }

    private fun hex(b: ByteArray): String {
        val sb = StringBuilder(b.size * 2)
        for (x in b) sb.append("%02x".format(x))
        return sb.toString()
    }

    private fun sha256(f: File): String = try {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().buffered(256 * 1024).use { ins ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        hex(md.digest())
    } catch (t: Throwable) {
        "error:" + t.javaClass.simpleName
    }
}

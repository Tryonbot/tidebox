package com.tidebox.vm.data

import android.net.Uri
import android.os.StatFs
import android.system.Os
import java.io.BufferedInputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlin.math.max

/**
 * 把 TideBox ROM 解包到私有目录，并逐文件回读 SHA-256 校验。
 *
 * 只写 filesDir/roms/<id>/system，不碰宿主系统分区，不需要 root。
 * 校验不靠"文件存在"：解完再读一遍算哈希，与清单逐条比对。
 */
class RomUnpacker(
    private val openStream: (Uri) -> java.io.InputStream?,
) {
    data class Result(
        val root: File,
        val written: Int,
        val links: Int,
        val verified: Int,
        val mismatched: Int,
        val bytes: Long,
        val elapsedMs: Long,
    )

    fun unpack(uri: Uri, manifest: RomManifest, root: File, progress: (String) -> Unit): Result {
        val started = System.currentTimeMillis()
        if (root.exists()) root.deleteRecursively()
        root.mkdirs()

        val free = StatFs(root.absolutePath).availableBytes
        val need = manifest.bytes + 256L * 1024 * 1024
        if (manifest.bytes > 0 && free < need) {
            throw IllegalStateException("空间不足：需要约 ${need / 1048576} MB，可用 ${free / 1048576} MB")
        }
        progress("目标：${root.absolutePath} · 可用 ${free / 1048576} MB")

        val expected = HashMap<String, String>(manifest.entries.size * 2)
        val linkEntries = HashMap<String, String>()
        manifest.entries.forEach {
            if (it.kind == "link") linkEntries[it.path] = it.hash else expected[it.path] = it.hash
        }

        var written = 0
        var bytes = 0L
        var lastReport = 0L
        openStream(uri).use { raw ->
            requireNotNull(raw) { "读不到 ROM 包" }
            ZipInputStream(BufferedInputStream(raw, 256 * 1024)).use { zip ->
                var e = zip.nextEntry
                while (e != null) {
                    val rel = normalize(e.name)
                    if (rel != null && !e.isDirectory) {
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
                        if (expected.containsKey(rel)) {
                            // 保存解包时的摘要，稍后回读比对时用它做参考日志
                            written++
                        }
                        applyMode(rel, out)
                        if (written % 200 == 0 || bytes - lastReport > 200L * 1024 * 1024) {
                            lastReport = bytes
                            progress("解出 $written 个文件 · ${bytes / 1048576} MB")
                        }
                    }
                    zip.closeEntry()
                    e = zip.nextEntry
                }
            }
        }

        // 还原符号链接（zip 里以"目标内容"保存，清单 k=link 标记）
        var links = 0
        linkEntries.forEach { (rel, target) ->
            val link = File(root, rel)
            link.parentFile?.mkdirs()
            if (link.exists() || java.nio.file.Files.isSymbolicLink(link.toPath())) link.delete()
            try {
                Os.symlink(target, link.absolutePath)
                links++
            } catch (_: Throwable) {
                // 某些文件系统不支持符号链接，忽略；客体兼容层会回退
            }
        }

        progress("解包完成：$written 文件 / $links 链接，开始逐文件回读校验")
        var verified = 0
        var mismatched = 0
        var checked = 0
        expected.forEach { (rel, hash) ->
            val f = File(root, rel)
            checked++
            val ok = f.isFile && hash.equals(sha256(f), ignoreCase = true)
            if (ok) verified++ else mismatched++
            if (checked % 500 == 0) progress("校验 $checked / ${expected.size}")
        }

        val elapsed = System.currentTimeMillis() - started
        progress("完成：写入 $written · 链接 $links · 校验通过 $verified · 不一致 $mismatched · ${elapsed / 1000}s")
        return Result(root, written, links, verified, max(mismatched, expected.size - verified), bytes, elapsed)
    }

    /** zip 内条目形如 system/app/Foo.apk；剥掉 system/ 前缀，得到相对系统根的路径。 */
    private fun normalize(name: String): String? {
        var rel = name.replace('\\', '/')
        if (rel.startsWith("/")) rel = rel.substring(1)
        if (rel == "tidebox_manifest.json") return null
        if (rel.startsWith("system/")) rel = rel.removePrefix("system/")
        if (rel.isBlank() || rel.endsWith("/") || rel.split('/').any { it == ".." || it == "." }) return null
        return rel
    }

    private fun applyMode(rel: String, f: File) {
        // normalize() 只剥掉最外层 system/；system-as-root GSI 里可执行文件位于
        // system/bin/、system/xbin/、system/apex/<name>/bin/ 等更深层路径，
        // 因此按"路径片段"判断而非仅看前缀，避免把 app_process64/linker64
        // 误设成 0644（缺执行位会导致 native 报"客体产物缺失"）。
        val segs = rel.split('/')
        val inExecDir = segs.any { it == "bin" || it == "xbin" || it == "sbin" }
        val exec = inExecDir || rel.endsWith(".so") ||
            segs.lastOrNull()?.let { it == "app_process" || it == "app_process32" ||
                it == "app_process64" || it == "linker" || it == "linker64" } == true
        try {
            Os.chmod(f.absolutePath, if (exec) 0b111101101 else 0b110100100) // 0755 / 0644
        } catch (_: Throwable) {
        }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().buffered(256 * 1024).use { ins ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = ins.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return buildString(64) { for (b in md.digest()) append("%02x".format(b)) }
    }
}

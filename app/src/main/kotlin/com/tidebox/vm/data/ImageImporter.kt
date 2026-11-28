package com.tidebox.vm.data

import android.net.Uri
import java.io.BufferedInputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * 把用户选中的文件变成一台可用实例：zip 就解包，裸 img 直接拷。
 * 产物全部落在应用私有目录，不需要存储权限。
 */
class ImageImporter(private val store: ImageStore) {

    fun import(uri: Uri, log: (String) -> Unit): VmProfile {
        val id = "android17"
        val dir = File(store.imageRoot(), id).apply { mkdirs() }
        dir.listFiles()?.forEach { if (it.isFile) it.delete() }

        val resolver = store.resolver()
        resolver.openInputStream(uri).use { raw ->
            requireNotNull(raw) { "读不到选中的文件" }
            val input = BufferedInputStream(raw)
            val head = ByteArray(4)
            input.mark(8)
            val read = input.read(head)
            input.reset()
            val isZip = read == 4 && head[0] == 0x50.toByte() && head[1] == 0x4B.toByte()

            if (isZip) {
                log("检测到 zip 包，开始解包…")
                val image = unpackZip(input, dir, log)
                    ?: throw IllegalStateException("zip 里没有 .img / .raw 镜像文件")
                log("解包完成：" + image.name + " · " + mb(image.length()))
                return VmProfile(
                    imagePath = image.absolutePath,
                    imageBytes = image.length(),
                    kind = VmProfile.KIND_ZIP,
                    state = VmProfile.STATE_READY,
                )
            }

            val target = File(dir, "system.img")
            log("按裸镜像处理，开始写入…")
            target.outputStream().use { out -> writeWithProgress(input, out, log) }
            log("写入完成：" + mb(target.length()))
            return VmProfile(
                imagePath = target.absolutePath,
                imageBytes = target.length(),
                kind = VmProfile.KIND_RAW,
                state = VmProfile.STATE_READY,
            )
        }
    }

    private fun unpackZip(input: InputStream, dir: File, log: (String) -> Unit): File? {
        var candidate: File? = null
        ZipInputStream(input).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val name = entry.name
                val isImage = name.endsWith(".img", true) || name.endsWith(".raw", true)
                if (!entry.isDirectory && isImage) {
                    val out = File(dir, name.substringAfterLast('/'))
                    out.outputStream().use { os -> copy(zip, os) }
                    log("解出 " + out.name + " · " + mb(out.length()))
                    val c = candidate
                    if (c == null || out.length() > c.length()) candidate = out
                } else if (!entry.isDirectory) {
                    log("跳过 " + name)
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        return candidate
    }

    private fun writeWithProgress(input: InputStream, out: java.io.OutputStream, log: (String) -> Unit) {
        val buffer = ByteArray(1 shl 16)
        var done = 0L
        var mark = 0L
        while (true) {
            val n = input.read(buffer)
            if (n <= 0) break
            out.write(buffer, 0, n)
            done += n
            if (done - mark > 64L * 1024 * 1024) {
                mark = done
                log("已写入 " + mb(done))
            }
        }
        out.flush()
    }

    private fun copy(input: InputStream, out: java.io.OutputStream): Long {
        val buffer = ByteArray(1 shl 16)
        var done = 0L
        while (true) {
            val n = input.read(buffer)
            if (n <= 0) break
            out.write(buffer, 0, n)
            done += n
        }
        return done
    }

    private fun mb(bytes: Long): String =
        if (bytes >= 1024L * 1024 * 1024) String.format("%.2f GB", bytes / 1024.0 / 1024 / 1024)
        else String.format("%d MB", bytes / 1024 / 1024)
}

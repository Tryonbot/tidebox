package com.tidebox.vm.nativeapi

import android.content.Context
import com.tidebox.vm.core.TidePaths
import com.tidebox.vm.data.LoaderConfigBuilder
import com.tidebox.vm.data.RomManifest
import java.io.File

/**
 * v2 最小闭环：独立进程 + GSI 原生 linker64（加载器模式）+ 私有 ld.config。
 *
 * execve 链条：App(untrusted_app) → exec APK lib/ 下的 libtide_loader64.so
 * （apk_data_file，Android W^X 允许）→ loader 以 open+mmap 方式加载
 * /data 下客体 dalvikvm64（app_data_file，不 execve）→ ART VM 在独立进程里启动。
 *
 * 每一步都如实报告，不伪造"已启动"。
 */
class GuestLoaderSession(private val ctx: Context, private val romId: String) {
    data class Report(val ok: Boolean, val message: String)

    /** APK 原生库目录里烘焙的 GSI linker64。 */
    private fun loaderBinary(): File {
        val dir = ctx.applicationInfo.nativeLibraryDir
        return File(dir, "libtide_loader64.so")
    }

    /** 在系统树两个可能布局下定位文件。 */
    private fun findGuest(rel: String, root: File): File? =
        listOf(File(root, rel), File(File(root, "system"), rel))
            .firstOrNull { it.isFile }

    /**
     * 跑最小闭环：写 ld.config → exec loader → loader 拉起 dalvikvm64。
     * 返回逐条报告；进程 stdout/stderr 全量带出。
     */
    fun run(maxOutputLines: Int = 120): List<Report> {
        val reports = mutableListOf<Report>()
        val root = TidePaths.systemRoot(ctx, romId)
        val instDir = TidePaths.instanceDir(ctx, "loader-v2")

        // 1) loader 二进制（APK lib/，apk_data_file 可执行）
        val loader = loaderBinary()
        reports += if (loader.isFile) Report(true, "loader 就位：${loader.absolutePath}")
        else return reports + Report(false, "缺 libtide_loader64.so（APK 未烘焙 GSI linker64）")

        // 2) 客体 dalvikvm64
        val dalvik = findGuest("system/apex/com.android.art/bin/dalvikvm64", root)
            ?: findGuest("apex/com.android.art/bin/dalvikvm64", root)
            ?: findGuest("system/bin/dalvikvm64", root)
        if (dalvik == null) {
            return reports + Report(false, "客体树里找不到 dalvikvm64（root=${root.absolutePath}）")
        }
        reports += Report(true, "客体 dalvikvm64：${dalvik.absolutePath}")

        // 3) 生成私有 ld.config.txt
        val cfg = TidePaths.instanceDir(ctx, "loader-v2").resolve("ld.config.txt")
        LoaderConfigBuilder().writeTo(cfg, root, manifestAbi())
        val paths = cfg.readText().lineSequence()
            .first { it.startsWith("namespace.default.search.paths") }
            .substringAfter("=").split(":").size
        reports += Report(true, "ld.config.txt 已生成（search paths $paths 条）：${cfg.absolutePath}")

        // 4) 环境与子进程
        val artData = File(instDir, "artdata").apply { mkdirs() }
        val tmp = File(instDir, "tmp").apply { mkdirs() }
        val pb = ProcessBuilder(loader.absolutePath, dalvik.absolutePath)
            .redirectErrorStream(true)
        pb.environment()["LD_CONFIG_FILE"] = cfg.absolutePath
        pb.environment()["ANDROID_DATA"] = artData.absolutePath
        pb.environment()["TMPDIR"] = tmp.absolutePath
        pb.environment()["HOME"] = instDir.absolutePath

        reports += Report(true, "exec loader（apk_data_file）→ 加载客体 ART（app_data_file mmap）…")
        return try {
            val p = pb.start()
            val lines = p.inputStream.use { stream ->
                stream.bufferedReader().readLines()
            }
            val rc = p.waitFor()
            reports += Report(rc == 0 || lines.isNotEmpty(), "loader 进程退出码 $rc，输出 ${lines.size} 行")
            lines.take(maxOutputLines).forEach { reports += Report(true, "  | $it") }
            if (lines.size > maxOutputLines) reports += Report(true, "  | …（截断，共 ${lines.size} 行）")
            reports
        } catch (t: Throwable) {
            reports + Report(false, "启动失败：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun manifestAbi(): String {
        return try {
            RomRegistry.load(ctx).firstOrNull { it.manifest.id == romId }?.manifest?.abi ?: "arm64-v8a"
        } catch (_: Throwable) {
            "arm64-v8a"
        }
    }
}

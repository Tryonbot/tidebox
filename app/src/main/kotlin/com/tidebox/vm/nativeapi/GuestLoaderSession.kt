package com.tidebox.vm.nativeapi

import android.content.Context
import com.tidebox.vm.core.TidePaths
import com.tidebox.vm.data.LoaderConfigBuilder
import com.tidebox.vm.data.RomManifest
import com.tidebox.vm.data.RomRegistry
import java.io.File

/**
 * v2 最小闭环：独立进程 + GSI 原生 linker64（加载器模式）+ 私有 ld.config + hello dex。
 *
 * execve 链条：App(untrusted_app) → exec APK lib/ 下的 libtide_loader64.so
 * （apk_data_file，Android W^X 允许）→ loader 以 open+mmap 方式加载
 * /data 下客体 dalvikvm64（app_data_file，不 execve）→ ART VM 在独立进程里跑 hello dex。
 *
 * 静态验证依据（2026-12-03，本地 GSI 树）：
 * - dalvikvm64 依赖闭包 13/13 在 search paths 全部命中
 * - linker64 二进制含 "error: expected absolute path"/"linker cannot load itself"，
 *   证明 production build 存在 `linker64 <绝对路径程序>` 加载器模式
 * - libartbase.so 含 ANDROID_ART_ROOT/ANDROID_APEX_ROOT/ANDROID_DATA env 查找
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

    /** 定位某个 APEX 的根目录（两种布局都试）。 */
    private fun findApexDir(name: String, root: File): File? =
        listOf(File(root, "apex/$name"), File(File(root, "system"), "apex/$name"))
            .firstOrNull { it.isDirectory }

    /**
     * 跑最小闭环：写 ld.config → exec loader → loader 拉起 dalvikvm64 → hello dex。
     */
    fun run(maxOutputLines: Int = 160): List<Report> {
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
        val cfg = instDir.resolve("ld.config.txt")
        LoaderConfigBuilder().writeTo(cfg, root, manifestAbi())
        val paths = cfg.readText().lineSequence()
            .first { it.startsWith("namespace.default.search.paths") }
            .substringAfter("=").split(":").size
        reports += Report(true, "ld.config.txt 已生成（search paths $paths 条）：${cfg.absolutePath}")

        // 4) boot classpath：art apex javalib + i18n core-icu4j
        val artApex = findApexDir("com.android.art", root)
        val i18nApex = findApexDir("com.android.i18n", root)
        if (artApex == null) {
            return reports + Report(false, "找不到 com.android.art APEX 目录")
        }
        val order = listOf("core-oj.jar", "core-libart.jar", "okhttp.jar", "bouncycastle.jar", "apache-xml.jar")
        val cp = mutableListOf<String>()
        for (j in order) File(artApex, "javalib/$j").takeIf { it.isFile }?.let { cp.add(it.absolutePath) }
        if (i18nApex != null) File(i18nApex, "javalib/core-icu4j.jar").takeIf { it.isFile }?.let { cp.add(it.absolutePath) }
        if (cp.isEmpty()) {
            reports += Report(false, "javalib 下没找到任何 boot classpath jar（art=${artApex.absolutePath}）")
        } else {
            reports += Report(true, "boot classpath ${cp.size} 个 jar：${cp.joinToString(":")}")
        }

        // 5) hello.dex 从 assets 复制到私有目录
        val hello = instDir.resolve("hello.dex")
        try {
            ctx.assets.open("hello.dex").use { input ->
                hello.outputStream().use { input.copyTo(it) }
            }
            reports += Report(true, "hello.dex 就位：${hello.absolutePath}（${hello.length()} 字节）")
        } catch (t: Throwable) {
            return reports + Report(false, "hello.dex 复制失败：${t.message}")
        }

        // 6) 环境与子进程（init 在真机上设的 ART root env，这里等价设置指向私有目录）
        val artData = File(instDir, "artdata").apply { mkdirs() }
        val tmp = File(instDir, "tmp").apply { mkdirs() }
        val pb = ProcessBuilder(
            loader.absolutePath, dalvik.absolutePath,
            "-Xbootclasspath:${cp.joinToString(":")}",
            "-cp", hello.absolutePath,
            "Hello",
        ).redirectErrorStream(true)
        pb.environment()["LD_CONFIG_FILE"] = cfg.absolutePath
        pb.environment()["ANDROID_ART_ROOT"] = artApex.absolutePath
        i18nApex?.let { pb.environment()["ANDROID_I18N_ROOT"] = it.absolutePath }
        findApexDir("com.android.tzdata", root)?.let {
            pb.environment()["ANDROID_TZDATA_ROOT"] = it.absolutePath
        }
        pb.environment()["ANDROID_DATA"] = artData.absolutePath
        pb.environment()["TMPDIR"] = tmp.absolutePath
        pb.environment()["HOME"] = instDir.absolutePath

        reports += Report(true, "exec loader（apk_data_file）→ 加载客体 ART（app_data_file mmap）→ Hello")
        return try {
            val p = pb.start()
            val lines = p.inputStream.use { it.bufferedReader().readLines() }
            val rc = p.waitFor()
            val helloOk = lines.any { it.contains("guest ART alive") }
            reports += Report(true, "loader 进程退出码 $rc，输出 ${lines.size} 行" +
                (if (helloOk) " —— hello dex 通过，客体 ART 真实运行" else ""))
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

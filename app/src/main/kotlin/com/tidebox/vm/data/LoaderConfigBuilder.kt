package com.tidebox.vm.data

import java.io.File

/**
 * v2 独立进程路线的 linker 配置生成（clean-room）。
 *
 * 原理：GSI 自带的 /apex/com.android.runtime/bin/linker64 编译期启用了
 * LD_CONFIG_FILE 环境变量（二进制内含该字符串，#ifdef 裁剪会连带剔除字符串，
 * 字符串存在即代码存在）。我们把 GSI linker64 烘焙进 APK lib/（apk_data_file，
 * untrusted_app 可 exec），exec 它并让它以"加载器模式"加载 /data 下的客体 ELF
 * （open+mmap PROT_EXEC，不 execve），从而绕开 W^X 对 app_data_file 的 execve 限制。
 *
 * 本文件生成它读取的 ld.config.txt：一个非隔离 default namespace，
 * search paths 指向私有目录下的客体全部库目录（bionic / ART / i18n / statsd / system）。
 * 没有路径映射——loader 看到的就是内核视角的真实私有路径。
 */
class LoaderConfigBuilder {
    fun build(systemRoot: File, abi: String): String {
        val libDirs = LinkedHashSet<String>()
        val roots = listOf(systemRoot, File(systemRoot, "system"))

        // 1) bionic 基础库最先
        roots.mapNotNull { r ->
            File(r, "apex/com.android.runtime/lib64/bionic").takeIf { it.isDirectory }
        }.forEach { libDirs.add(it.absolutePath) }

        // 2) ART / i18n / statsd 等关键 APEX
        val priority = listOf("com.android.art", "com.android.i18n", "com.android.os.statsd")
        for (r in roots) {
            val apexBase = File(r, "apex")
            if (apexBase.isDirectory) {
                for (name in priority) {
                    File(apexBase, "$name/lib64").takeIf { it.isDirectory }?.let { libDirs.add(it.absolutePath) }
                }
            }
        }

        // 3) system 树 lib64（含 heapprofd_client_api 等散件）
        for (r in roots) {
            listOf("lib64", "system/lib64", "system-ext/lib64", "system/system-ext/lib64").forEach {
                File(r, it).takeIf { d -> d.isDirectory }?.let { d -> libDirs.add(d.absolutePath) }
            }
        }

        // 4) 其余 APEX lib64 兜底
        for (r in roots) {
            File(r, "apex").listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach {
                File(it, "lib64").takeIf { d -> d.isDirectory }?.let { d -> libDirs.add(d.absolutePath) }
            }
        }

        val paths = libDirs.joinToString(":")
        val root = systemRoot.absolutePath

        // ART lib64 目录单独成 namespace：dalvikvm64 内部会引用 com_android_art
        // （strings 取证：android_get_exported_namespace/android_link_namespaces），
        // 不定义时退化为警告，定义后供 classloader 加载 native 库使用。
        val artDirs = libDirs.filter { it.contains("/com.android.art/") }

        return buildString {
            appendLine("# TideBox v2 guest loader config（由 App 生成，勿手改）")
            appendLine("dir.guest = $root")
            appendLine("dir.guest = $root/system")
            appendLine()
            appendLine("[guest]")
            appendLine("additional.namespaces = com_android_art")
            appendLine("namespace.default.isolated = false")
            appendLine("namespace.default.visible = true")
            appendLine("namespace.default.search.paths = $paths")
            appendLine("namespace.default.permitted.paths = $root:$paths")
            appendLine("namespace.default.links = com_android_art")
            appendLine("namespace.default.link.com_android_art.allow_all_shared_libs = true")
            appendLine()
            appendLine("namespace.com_android_art.isolated = false")
            appendLine("namespace.com_android_art.visible = true")
            appendLine("namespace.com_android_art.search.paths = ${artDirs.joinToString(":")}")
            appendLine("namespace.com_android_art.permitted.paths = $root")
        }
    }

    fun writeTo(file: File, systemRoot: File, abi: String) {
        file.parentFile?.mkdirs()
        file.writeText(build(systemRoot, abi), Charsets.UTF_8)
    }
}

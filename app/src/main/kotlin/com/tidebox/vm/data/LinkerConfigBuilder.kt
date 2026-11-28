package com.tidebox.vm.data

import java.io.File

/**
 * linker 命名空间配置生成（原理级实现）。
 *
 * 目标：客体的 .so 优先加载；Bionic / 图形 / 媒体兼容库前置；
 * 每个命名空间声明 search path 与 permitted path，isolated=true 防止宿主库串入。
 *
 * 产物是 ld.config.txt，由 native 层在 exec app_process 前通过环境变量/挂载点生效。
 */
class LinkerConfigBuilder {
    fun build(systemRoot: File, abi: String): String {
        val lib = "$systemRoot/lib64"
        val bionic = "$systemRoot/apex/com.android.runtime/lib64/bionic"
        val art = "$systemRoot/apex/com.android.art/lib64"

        return buildString {
            append("# TideBox guest linker namespace config\n")
            append("[global]\n")
            append("additional.namespaces=guest,compliant\n")
            append("namespace.default.isolated=true\n")
            append("namespace.default.visible=true\n")
            append("namespace.default.search.paths=$bionic\n")
            append("namespace.default.permitted.paths=$bionic\n")
            append("namespace.default.asan.search.paths=$bionic\n\n")

            // guest：客体 lib 优先
            append("namespace.guest.isolated=true\n")
            append("namespace.guest.visible=true\n")
            append("namespace.guest.search.paths=$lib\n")
            append("namespace.guest.permitted.paths=$lib:$systemRoot/vendor/lib64\n")
            append("namespace.guest.links=default\n\n")

            // compliant：Bionic / 图形 / 媒体兼容库前置
            append("namespace.compliant.isolated=true\n")
            append("namespace.compliant.visible=true\n")
            append("namespace.compliant.search.paths=$art:$bionic\n")
            append("namespace.compliant.permitted.paths=$art:$bionic:$systemRoot/vendor/lib64\n")
            append("namespace.compliant.links=default\n")
        }
    }

    fun writeTo(file: File, systemRoot: File, abi: String) {
        file.parentFile?.mkdirs()
        file.writeText(build(systemRoot, abi), Charsets.UTF_8)
    }
}

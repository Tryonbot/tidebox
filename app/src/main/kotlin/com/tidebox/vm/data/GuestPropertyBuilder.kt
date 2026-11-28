package com.tidebox.vm.data

import java.io.File

/**
 * 私有属性装载（原理级实现）。
 *
 * 顺序规则：基础属性 -> ABI/API 属性 -> 显示属性 -> 设备伪装 -> 客体覆盖值最后写。
 * 这与宿主 build.prop 完全隔离：属性服务只在实例内可见（见 native 层 property broker）。
 */
class GuestPropertyBuilder {

    /** 按 key 合并，后写覆盖先写；最后输出为 key=value 行。 */
    fun build(
        manifest: RomManifest,
        densityDpi: Int,
        width: Int,
        height: Int,
        deviceProfile: Map<String, String> = emptyMap(),
        overrides: Map<String, String> = emptyMap(),
    ): String {
        val props = LinkedHashMap<String, String>()

        // 1) 基础身份：全部标记为客体私有，不暴露宿主
        props += mapOf(
            "ro.tidebox.runtime" to "guest",
            "ro.build.version.release" to "17",
            "ro.build.version.sdk" to manifest.apiLevel.toString(),
            "ro.product.cpu.abi" to manifest.abi,
            "ro.product.cpu.abilist" to manifest.abi,
            "persist.sys.usb.config" to "none",
        )

        // 2) 显示几何
        props += mapOf(
            "ro.sf.lcd_density" to densityDpi.toString(),
            "persist.wm.size" to "${width}x$height",
        )

        // 3) 设备伪装（可选）：型号、品牌、指纹等
        props.putAll(deviceProfile)

        // 4) 客体覆盖值最后写：任何用户/ROM 指定值优先级最高
        props.putAll(overrides)

        // ro.* 一旦写入不可变，这里只在生成阶段保证顺序，运行期由 native 属性服务拒绝改写
        return buildString {
            append("# TideBox private guest properties\n")
            props.forEach { (k, v) -> append(k).append('=').append(v).append('\n') }
        }
    }

    fun writeTo(file: File, content: String) {
        file.parentFile?.mkdirs()
        file.writeText(content, Charsets.UTF_8)
    }
}

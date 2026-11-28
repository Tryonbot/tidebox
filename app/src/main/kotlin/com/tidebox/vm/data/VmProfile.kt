package com.tidebox.vm.data

/**
 * 一台虚拟机的本地描述。
 *
 * 系统镜像不进安装包：要么由用户在应用内下载 AOSP GSI，要么由用户自己提供 zip/img。
 * 装包因此只有几 MB，也避免把第三方系统镜像打进分发物。
 */
data class VmProfile(
    val id: String,
    val name: String = "Android 17",
    /** 镜像文件绝对路径；空串表示还没有镜像。 */
    val imagePath: String = "",
    val imageBytes: Long = 0L,
    /** 镜像来源：download / local。 */
    val imageSource: String = "",
    val state: String = STATE_EMPTY,
) {
    companion object {
        const val STATE_EMPTY = "empty"
        const val STATE_READY = "ready"
        const val SOURCE_DOWNLOAD = "download"
        const val SOURCE_LOCAL = "local"
    }
}

package com.tidebox.vm.data

import org.json.JSONObject

data class VmProfile(
    val id: String = "android17",
    val name: String = "Android 17 测试实例",
    val imagePath: String = "",
    val imageBytes: Long = 0L,
    val kind: String = KIND_RAW,
    val state: String = STATE_EMPTY,
    val cpuCores: Int = 4,
    val memoryMb: Int = 4096,
    val width: Int = 1080,
    val height: Int = 2400,
    val dpi: Int = 480,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("imagePath", imagePath)
        put("imageBytes", imageBytes)
        put("kind", kind)
        put("state", state)
        put("cpuCores", cpuCores)
        put("memoryMb", memoryMb)
        put("width", width)
        put("height", height)
        put("dpi", dpi)
    }

    companion object {
        const val KIND_ZIP = "zip"
        const val KIND_RAW = "raw"

        const val STATE_EMPTY = "empty"
        const val STATE_READY = "ready"
        const val STATE_PREPARING = "preparing"
        const val STATE_RUNNING = "running"
        const val STATE_STOPPED = "stopped"
        const val STATE_ERROR = "error"

        fun fromJson(o: JSONObject): VmProfile = VmProfile(
            id = o.optString("id", "android17"),
            name = o.optString("name", "Android 17 测试实例"),
            imagePath = o.optString("imagePath", ""),
            imageBytes = o.optLong("imageBytes", 0L),
            kind = o.optString("kind", KIND_RAW),
            state = o.optString("state", STATE_EMPTY),
            cpuCores = o.optInt("cpuCores", 4),
            memoryMb = o.optInt("memoryMb", 4096),
            width = o.optInt("width", 1080),
            height = o.optInt("height", 2400),
            dpi = o.optInt("dpi", 480),
        )
    }
}

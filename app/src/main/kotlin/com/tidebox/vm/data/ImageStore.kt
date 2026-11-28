package com.tidebox.vm.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 虚拟机清单持久化：一个 JSON 数组放进 SharedPreferences。 */
class ImageStore(context: Context) {
    private val prefs = context.getSharedPreferences("tidebox", Context.MODE_PRIVATE)

    fun load(): List<VmProfile> {
        val raw = prefs.getString("profiles", null) ?: return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            (0 until array.length()).map { index ->
                val item = array.getJSONObject(index)
                VmProfile(
                    id = item.getString("id"),
                    name = item.optString("name", "Android 17"),
                    imagePath = item.optString("imagePath"),
                    imageBytes = item.optLong("imageBytes"),
                    imageSource = item.optString("imageSource"),
                    state = item.optString("state", VmProfile.STATE_EMPTY),
                )
            }
        }.getOrDefault(emptyList())
    }

    fun save(profiles: List<VmProfile>) {
        val array = JSONArray()
        profiles.forEach { profile ->
            array.put(
                JSONObject()
                    .put("id", profile.id)
                    .put("name", profile.name)
                    .put("imagePath", profile.imagePath)
                    .put("imageBytes", profile.imageBytes)
                    .put("imageSource", profile.imageSource)
                    .put("state", profile.state),
            )
        }
        prefs.edit().putString("profiles", array.toString()).apply()
    }

    /** 镜像落盘位置：应用私有目录，不需要任何存储权限。 */
    fun imageDir(context: Context): File = File(context.filesDir, "images").apply { mkdirs() }
}

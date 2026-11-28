package com.tidebox.vm.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * TideBox ROM 清单（schema=tidebox-rom/1）。
 *
 * 这是本项目自定义的 ROM 契约，字段、命名、结构都与其它运行时无关。
 * 由 tools/pack/build_manifest.py 生成，App 侧解析并据此逐文件校验。
 */
data class RomManifest(
    val schema: String,
    val id: String,
    val name: String,
    val apiLevel: Int,
    val abi: String,
    val source: String,
    val files: Int,
    val apks: Int,
    val links: Int,
    val bytes: Long,
    val hasFramework: Boolean,
    val hasBin: Boolean,
    val hasArt: Boolean,
    val entries: List<ManifestEntry>,
) {
    data class ManifestEntry(val path: String, val size: Long, val hash: String, val kind: String)

    /** 体检：能否进入解包阶段。 */
    val runnable: Boolean
        get() = schema == "tidebox-rom/1" && hasFramework && hasBin && entries.isNotEmpty()

    fun summary(): String = "$files 文件 · $apks APK · $links 链接 · %.0f MB".format(bytes / 1048576.0)

    companion object {
        fun parse(raw: String): RomManifest {
            val o = JSONObject(raw)
            val schema = o.optString("schema", "")
            require(schema == "tidebox-rom/1") { "不认识的清单格式：$schema（需要 tidebox-rom/1）" }

            val stats = o.optJSONObject("stats") ?: JSONObject()
            val checks = o.optJSONObject("checks") ?: JSONObject()
            val arr: JSONArray = o.optJSONArray("files") ?: JSONArray()
            val entries = ArrayList<ManifestEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val e = arr.getJSONObject(i)
                val p = e.optString("p", "")
                if (p.isEmpty() || p.startsWith("/") || p.split('/').any { it == ".." || it == "." }) continue
                entries.add(
                    ManifestEntry(
                        path = p,
                        size = e.optLong("s", 0L),
                        hash = e.optString("h", ""),
                        kind = e.optString("k", "file"),
                    ),
                )
            }
            return RomManifest(
                schema = schema,
                id = o.optString("id", "rom"),
                name = o.optString("name", "Android ROM"),
                apiLevel = o.optInt("apiLevel", 0),
                abi = o.optString("abi", "arm64-v8a"),
                source = o.optString("source", ""),
                files = stats.optInt("files", entries.size),
                apks = stats.optInt("apks", 0),
                links = stats.optInt("links", 0),
                bytes = stats.optLong("bytes", 0L),
                hasFramework = checks.optBoolean("framework", false),
                hasBin = checks.optBoolean("bin", false),
                hasArt = checks.optBoolean("art", false),
                entries = entries,
            )
        }
    }
}

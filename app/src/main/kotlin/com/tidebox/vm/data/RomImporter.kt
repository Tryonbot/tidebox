package com.tidebox.vm.data

import android.net.Uri
import java.io.BufferedInputStream
import java.util.zip.ZipInputStream

/**
 * ROM 入库与体检（只读，不落盘）。
 *
 * 先回答"这个包能不能跑"：必须是 TideBox ROM zip，带 tidebox_manifest.json，
 * 且清单体检通过。不下载、不内置任何 ROM。
 */
class RomImporter(private val openStream: (Uri) -> java.io.InputStream?) {
    data class Scan(val manifest: RomManifest, val entryCountInZip: Int, val rawJson: String)

    fun scan(uri: Uri): Scan {
        var manifestRaw: String? = null
        var zipEntries = 0
        openStream(uri).use { raw ->
            requireNotNull(raw) { "读不到选中的文件" }
            ZipInputStream(BufferedInputStream(raw)).use { zip ->
                var e = zip.nextEntry
                while (e != null) {
                    zipEntries++
                    if (!e.isDirectory && e.name == "tidebox_manifest.json") {
                        manifestRaw = zip.readBytes().toString(Charsets.UTF_8)
                    }
                    zip.closeEntry()
                    e = zip.nextEntry
                }
            }
        }
        requireNotNull(manifestRaw) {
            "包里没有 tidebox_manifest.json。请先用 tools/pack 把 GSI 系统树打包成 TideBox ROM。"
        }
        val manifest = RomManifest.parse(manifestRaw!!)
        require(manifest.runnable) {
            "清单体检未通过：framework=${manifest.hasFramework} bin=${manifest.hasBin}。需要完整的 Android 系统树。"
        }
        return Scan(manifest, zipEntries, manifestRaw!!)
    }
}

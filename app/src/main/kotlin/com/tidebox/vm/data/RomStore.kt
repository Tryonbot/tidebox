package com.tidebox.vm.data

import android.content.ContentResolver
import android.content.Context
import java.io.File
import org.json.JSONObject

class RomStore(private val context: Context) {

    private val prefs = context.getSharedPreferences("tidebox", Context.MODE_PRIVATE)

    fun resolver(): ContentResolver = context.contentResolver

    fun romsRoot(): File = File(context.filesDir, "roms").apply { mkdirs() }

    fun romDir(id: String): File = File(romsRoot(), id).apply { mkdirs() }

    fun loadPackage(): RomPackage? {
        val raw = prefs.getString(KEY, null) ?: return null
        return try {
            RomPackage.fromJson(JSONObject(raw))
        } catch (t: Throwable) {
            null
        }
    }

    fun savePackage(p: RomPackage) {
        prefs.edit().putString(KEY, p.toJson().toString()).apply()
    }

    fun clearPackage() {
        prefs.edit().remove(KEY).apply()
    }

    companion object {
        private const val KEY = "rom_package_v2"
    }
}

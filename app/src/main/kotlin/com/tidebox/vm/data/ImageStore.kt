package com.tidebox.vm.data

import android.content.ContentResolver
import android.content.Context
import java.io.File
import org.json.JSONObject

class ImageStore(private val context: Context) {

    private val prefs = context.getSharedPreferences("tidebox", Context.MODE_PRIVATE)

    fun resolver(): ContentResolver = context.contentResolver

    fun imageRoot(): File = File(context.filesDir, "images").apply { mkdirs() }

    fun instanceRoot(): File = File(context.filesDir, "instances").apply { mkdirs() }

    fun instanceDir(id: String): File = File(instanceRoot(), id).apply { mkdirs() }

    fun loadProfile(): VmProfile? {
        val raw = prefs.getString(KEY_PROFILE, null) ?: return null
        return try {
            VmProfile.fromJson(JSONObject(raw))
        } catch (t: Throwable) {
            null
        }
    }

    fun saveProfile(profile: VmProfile) {
        prefs.edit().putString(KEY_PROFILE, profile.toJson().toString()).apply()
    }

    fun updateState(state: String) {
        val p = loadProfile() ?: return
        saveProfile(p.copy(state = state))
    }

    companion object {
        private const val KEY_PROFILE = "profile_v1"
    }
}

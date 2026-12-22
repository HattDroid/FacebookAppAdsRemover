package tn.loukious.facebookappadsremover.ui

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import org.json.JSONObject
import tn.loukious.facebookappadsremover.core.Settings

/** The module's settings as a JSON file: `{"format": "...", "settings": {key: value}}`. */
object ConfigBackup {
    const val FILE_NAME = "FBAR-settings.json"
    const val FOLDER = "FacebookAppAdsRemover"
    const val MAX_BYTES = 1 shl 20
    private const val FORMAT = "fbar-settings-1"

    private val toggles = (TOGGLE_SECTIONS.flatMap { it.toggles } + DEBUG_TOGGLES).map { it.key }.toSet()
    private val speeds = VIDEO_SPEED_CHOICES.map { it.first }.toSet()

    fun encode(values: Map<String, Any>): String {
        val settings = JSONObject()
        for ((key, value) in values.toSortedMap()) settings.put(key, value)
        return JSONObject().put("format", FORMAT).put("settings", settings).toString(2)
    }

    /** The known settings in [text], or null when it is not a settings backup. Anything else is left out. */
    fun decode(text: String): Map<String, Any>? {
        val json = runCatching { JSONObject(text) }.getOrNull()
        if (json?.optString("format") != FORMAT) return null
        val settings = json.optJSONObject("settings") ?: return null
        val result = LinkedHashMap<String, Any>()
        for (key in settings.keys()) {
            val value = settings.get(key)
            val valid = when (key) {
                in toggles -> value is Boolean
                Settings.FEED_KEYWORDS -> value is String
                Settings.VIDEO_SPEED -> value in speeds
                else -> false
            }
            if (valid) result[key] = value
        }
        return result.takeIf { it.isNotEmpty() }
    }
}

/**
 * Keeps a copy of the settings in Download/FacebookAppAdsRemover, which stays
 * there when the app is uninstalled. A reinstalled app has no access to the
 * old file and cannot overwrite it; restoring goes through the file picker.
 */
class ConfigAutoSave(context: Context) {
    private val app = context.applicationContext
    private val state = app.getSharedPreferences("config_backup", Context.MODE_PRIVATE)
    private val thread = HandlerThread("config-backup").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile
    private var pending: String? = null

    val supported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    /** Saves [text] shortly after the last call. */
    fun schedule(text: String, delayMillis: Long = 500) {
        if (!supported) return
        pending = text
        handler.removeCallbacksAndMessages(null)
        handler.postDelayed(::write, delayMillis)
    }

    /** Saves what is still waiting right away. */
    fun flush() = pending?.let { schedule(it, 0) }

    /** Starts a new file, so that settings from before a reset are kept. */
    fun startNewFile() = state.edit().remove(KEY_URI).apply()

    fun close() {
        flush()
        thread.quitSafely()
    }

    private fun write() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val text = pending ?: return
        pending = null
        val saved = state.getString(KEY_URI, null)?.let(Uri::parse)
        if (saved != null && writeTo(saved, text)) return
        runCatching {
            val row = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, ConfigBackup.FILE_NAME)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                put(
                    MediaStore.MediaColumns.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DOWNLOADS}/${ConfigBackup.FOLDER}",
                )
            }
            val created = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, row)
            if (created != null && writeTo(created, text)) {
                state.edit().putString(KEY_URI, created.toString()).apply()
            }
        }.onFailure { android.util.Log.w("FBAR.Settings", "Settings backup failed", it) }
    }

    private fun writeTo(uri: Uri, text: String): Boolean = runCatching {
        app.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) }
    }.isSuccess

    private companion object {
        const val KEY_URI = "file"
    }
}

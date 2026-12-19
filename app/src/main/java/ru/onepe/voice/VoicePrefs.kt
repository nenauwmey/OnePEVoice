package ru.onepe.voice

import android.content.Context
import java.util.UUID

class VoicePrefs(context: Context) {
    private val prefs = context.getSharedPreferences("onepe_voice", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
        set(value) = prefs.edit().putString(KEY_SERVER_URL, value.trim()).apply()

    var muted: Boolean
        get() = prefs.getBoolean(KEY_MUTED, false)
        set(value) = prefs.edit().putBoolean(KEY_MUTED, value).apply()

    var deafened: Boolean
        get() = prefs.getBoolean(KEY_DEAFENED, false)
        set(value) = prefs.edit().putBoolean(KEY_DEAFENED, value).apply()

    var overlayX: Int
        get() = prefs.getInt(KEY_OVERLAY_X, 24)
        set(value) = prefs.edit().putInt(KEY_OVERLAY_X, value).apply()

    var overlayY: Int
        get() = prefs.getInt(KEY_OVERLAY_Y, 180)
        set(value) = prefs.edit().putInt(KEY_OVERLAY_Y, value).apply()

    val installId: String
        get() {
            val existing = prefs.getString(KEY_INSTALL_ID, null)
            if (!existing.isNullOrBlank()) return existing
            val created = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_INSTALL_ID, created).apply()
            return created
        }

    companion object {
        const val DEFAULT_SERVER_URL = "wss://voice.onepe.fun/ws"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_MUTED = "muted"
        private const val KEY_DEAFENED = "deafened"
        private const val KEY_OVERLAY_X = "overlay_x"
        private const val KEY_OVERLAY_Y = "overlay_y"
        private const val KEY_INSTALL_ID = "install_id"
    }
}

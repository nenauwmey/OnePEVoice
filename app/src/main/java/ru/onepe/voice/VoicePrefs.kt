package ru.onepe.voice

import android.content.Context
import org.json.JSONObject
import java.util.UUID

class VoicePrefs(context: Context) {
    private val prefs = context.getSharedPreferences("onepe_voice", Context.MODE_PRIVATE)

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

    var mutedPlayers: Set<String>
        get() = prefs.getStringSet(KEY_MUTED_PLAYERS, emptySet())?.toSet() ?: emptySet()
        set(value) = prefs.edit().putStringSet(KEY_MUTED_PLAYERS, value.toSet()).apply()

    fun getPlayerVolume(uuid: String): Float {
        if (uuid.isBlank()) return 1.0f
        val raw = prefs.getString(KEY_PLAYER_VOLUMES, null) ?: return 1.0f
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return 1.0f
        return obj.optDouble(uuid, 1.0).toFloat().coerceIn(0f, 2f)
    }

    fun setPlayerVolume(uuid: String, volume: Float) {
        if (uuid.isBlank()) return
        val clamped = volume.coerceIn(0f, 2f)
        val raw = prefs.getString(KEY_PLAYER_VOLUMES, null)
        val obj = if (raw != null) runCatching { JSONObject(raw) }.getOrNull() ?: JSONObject() else JSONObject()
        if (kotlin.math.abs(clamped - 1.0f) < 0.01f) {
            obj.remove(uuid)
        } else {
            obj.put(uuid, clamped.toDouble())
        }
        prefs.edit().putString(KEY_PLAYER_VOLUMES, obj.toString()).apply()
    }

    val installId: String
        get() {
            val existing = prefs.getString(KEY_INSTALL_ID, null)
            if (!existing.isNullOrBlank()) return existing
            val created = UUID.randomUUID().toString()
            prefs.edit().putString(KEY_INSTALL_ID, created).apply()
            return created
        }

    companion object {
        const val SERVER_URL = "wss://onepe.fun/ws"
        private const val KEY_MUTED = "muted"
        private const val KEY_DEAFENED = "deafened"
        private const val KEY_OVERLAY_X = "overlay_x"
        private const val KEY_OVERLAY_Y = "overlay_y"
        private const val KEY_MUTED_PLAYERS = "muted_players"
        private const val KEY_PLAYER_VOLUMES = "player_volumes"
        private const val KEY_INSTALL_ID = "install_id"
    }
}

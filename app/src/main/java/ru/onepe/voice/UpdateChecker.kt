package ru.onepe.voice

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

data class ReleaseUpdate(
    val version: String,
    val changelog: String,
    val url: String,
)

object UpdateChecker {
    private const val LATEST_API = "https://api.github.com/repos/nenauwmey/OnePEVoice/releases/latest"
    private const val CHANNEL_ID = "onepe_voice_updates"
    private const val NOTIF_ID = 2048

    private val http = OkHttpClient.Builder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())

    fun checkAsync(
        context: Context,
        notifyIfFound: Boolean = true,
        onResult: ((ReleaseUpdate?) -> Unit)? = null,
    ) {
        val appCtx = context.applicationContext
        Thread {
            val update = runCatching { fetchLatest() }.getOrNull()
            if (update != null && notifyIfFound) {
                showNotification(appCtx, update)
            }
            if (onResult != null) {
                mainHandler.post { onResult(update) }
            }
        }.start()
    }

    private fun fetchLatest(): ReleaseUpdate? {
        val req = Request.Builder()
            .url(LATEST_API)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "OnePEVoice/${BuildConfig.VERSION_NAME}")
            .build()

        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return null
            val body = resp.body?.string() ?: return null
            val json = JSONObject(body)
            val tag = json.optString("tag_name").trim()
            if (tag.isEmpty()) return null
            val remoteVer = tag.removePrefix("v").removePrefix("V")
            if (!isNewer(remoteVer, BuildConfig.VERSION_NAME)) return null

            val notes = json.optString("body").trim().ifEmpty { "Без описания изменений." }
            val htmlUrl = json.optString("html_url").ifEmpty {
                "https://github.com/nenauwmey/OnePEVoice/releases/latest"
            }
            return ReleaseUpdate(
                version = tag,
                changelog = notes,
                url = htmlUrl,
            )
        }
    }

    private fun isNewer(remote: String, current: String): Boolean {
        val r = remote.split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val c = current.split(".").map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val max = maxOf(r.size, c.size)
        for (i in 0 until max) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }

    private fun showNotification(context: Context, update: ReleaseUpdate) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Обновления OnePE Voice",
                NotificationManager.IMPORTANCE_DEFAULT,
            )
            nm.createNotificationChannel(ch)
        }

        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(Intent.ACTION_VIEW, Uri.parse(update.url)),
            PendingIntent.FLAG_IMMUTABLE,
        )

        val shortNotes = update.changelog.lineSequence()
            .filter { it.isNotBlank() }
            .take(5)
            .joinToString("\n")

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic_on)
            .setContentTitle("Вышло обновление ${update.version}")
            .setContentText(shortNotes.lineSequence().firstOrNull() ?: "Нажми, чтобы скачать")
            .setStyle(NotificationCompat.BigTextStyle().bigText(shortNotes))
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()

        nm.notify(NOTIF_ID, notif)
    }
}

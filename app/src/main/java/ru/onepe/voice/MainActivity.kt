package ru.onepe.voice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import ru.onepe.voice.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: VoicePrefs
    private var waitingOverlayReturn = false
    private var restrictedHintExpanded = false

    private val audioPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        refreshUi()
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        refreshUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = VoicePrefs(this)
        binding.tvVersionBadge.text = "v${BuildConfig.VERSION_NAME}"
        binding.tvDeviceInfo.text = DeviceIdentity.collect(prefs).displaySummary()

        binding.rowMic.setOnClickListener {
            if (!hasMicPermission()) {
                audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
            } else {
                Toast.makeText(this, "Микрофон уже разрешён", Toast.LENGTH_SHORT).show()
            }
        }

        binding.rowOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                openOverlaySettings()
            } else {
                Toast.makeText(this, "Показ поверх окон уже разрешён", Toast.LENGTH_SHORT).show()
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            binding.dividerNotif.visibility = View.VISIBLE
            binding.rowNotif.visibility = View.VISIBLE
            binding.rowNotif.setOnClickListener {
                if (!hasNotifPermission()) {
                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    Toast.makeText(this, "Уведомления уже разрешены", Toast.LENGTH_SHORT).show()
                }
            }
        }

        binding.tvRestrictedToggle.setOnClickListener {
            restrictedHintExpanded = !restrictedHintExpanded
            refreshRestrictedHint()
        }

        binding.btnOpenAppInfo.setOnClickListener {
            openAppInfoSettings()
        }

        binding.btnStart.setOnClickListener {
            if (!hasMicPermission()) {
                audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return@setOnClickListener
            }
            if (!Settings.canDrawOverlays(this)) {
                openOverlaySettings()
                return@setOnClickListener
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotifPermission()) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }

            val intent = Intent(this, VoiceOverlayService::class.java)
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(this, "Плашка запущена", Toast.LENGTH_SHORT).show()
            binding.btnStart.postDelayed({ refreshUi() }, 200)
        }

        binding.btnStop.setOnClickListener {
            stopService(Intent(this, VoiceOverlayService::class.java))
            Toast.makeText(this, "Войс остановлен", Toast.LENGTH_SHORT).show()
            binding.btnStop.postDelayed({ refreshUi() }, 200)
        }

        UpdateChecker.checkAsync(this, notifyIfFound = true) { update ->
            if (update != null && !isFinishing) {
                AlertDialog.Builder(this)
                    .setTitle("Доступно обновление ${update.version}")
                    .setMessage(update.changelog)
                    .setPositiveButton("Скачать") { _, _ ->
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(update.url)))
                    }
                    .setNegativeButton("Позже", null)
                    .show()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (waitingOverlayReturn) {
            waitingOverlayReturn = false
            if (!Settings.canDrawOverlays(this)) {
                restrictedHintExpanded = true
            }
        }
        refreshUi()
    }

    private fun openOverlaySettings() {
        waitingOverlayReturn = true
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        runCatching { startActivity(intent) }.onFailure {
            openAppInfoSettings()
        }
    }

    private fun openAppInfoSettings() {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:$packageName"),
        )
        startActivity(intent)
    }

    private fun refreshUi() {
        val micOk = hasMicPermission()
        val overlayOk = Settings.canDrawOverlays(this)
        val notifOk = hasNotifPermission()
        val running = VoiceOverlayService.isRunning

        // Mic row
        binding.badgeMic.setBackgroundResource(
            if (micOk) R.drawable.bg_icon_badge_green else R.drawable.bg_icon_badge,
        )
        binding.iconMic.setColorFilter(
            if (micOk) Color.parseColor("#22C55E") else Color.parseColor("#F4F6FA"),
        )
        binding.tvMicState.text = if (micOk) "Разрешён" else "Нужен, чтобы говорить в игре"
        binding.tvMicState.setTextColor(
            Color.parseColor(if (micOk) "#22C55E" else "#94A0B8"),
        )
        binding.trailingMic.setImageResource(
            if (micOk) R.drawable.ic_check else R.drawable.ic_chevron_right,
        )

        // Overlay row
        binding.badgeOverlay.setBackgroundResource(
            if (overlayOk) R.drawable.bg_icon_badge_green else R.drawable.bg_icon_badge,
        )
        binding.iconOverlay.setColorFilter(
            if (overlayOk) Color.parseColor("#22C55E") else Color.parseColor("#F4F6FA"),
        )
        binding.tvOverlayState.text = if (overlayOk) "Разрешено" else "Для плашки поверх Minecraft"
        binding.tvOverlayState.setTextColor(
            Color.parseColor(if (overlayOk) "#22C55E" else "#94A0B8"),
        )
        binding.trailingOverlay.setImageResource(
            if (overlayOk) R.drawable.ic_check else R.drawable.ic_chevron_right,
        )

        // Notifications row (Android 13+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            binding.badgeNotif.setBackgroundResource(
                if (notifOk) R.drawable.bg_icon_badge_green else R.drawable.bg_icon_badge,
            )
            binding.iconNotif.setColorFilter(
                if (notifOk) Color.parseColor("#22C55E") else Color.parseColor("#F4F6FA"),
            )
            binding.tvNotifState.text = if (notifOk) "Разрешены" else "Статус работы и обновления"
            binding.tvNotifState.setTextColor(
                Color.parseColor(if (notifOk) "#22C55E" else "#94A0B8"),
            )
            binding.trailingNotif.setImageResource(
                if (notifOk) R.drawable.ic_check else R.drawable.ic_chevron_right,
            )
        }

        // Top status pill
        when {
            running -> {
                binding.viewMainStatusDot.background.mutate().setTint(Color.parseColor("#22C55E"))
                binding.tvMainStatus.text = "Плашка запущена — можно заходить в игру"
            }
            micOk && overlayOk -> {
                binding.viewMainStatusDot.background.mutate().setTint(Color.parseColor("#22C55E"))
                binding.tvMainStatus.text = "Всё готово к запуску"
            }
            else -> {
                binding.viewMainStatusDot.background.mutate().setTint(Color.parseColor("#F59E0B"))
                val missing = buildList {
                    if (!micOk) add("микрофон")
                    if (!overlayOk) add("поверх окон")
                }.joinToString(" и ")
                binding.tvMainStatus.text = "Выдай разрешение: $missing"
            }
        }

        // Primary / Stop buttons
        val ready = micOk && overlayOk
        if (running) {
            binding.btnStart.visibility = View.GONE
            binding.btnStop.visibility = View.VISIBLE
        } else {
            binding.btnStart.visibility = View.VISIBLE
            binding.btnStop.visibility = View.GONE
            binding.btnStart.text = when {
                ready -> "Запустить плашку"
                !micOk -> "Разрешить микрофон"
                else -> "Разрешить поверх окон"
            }
        }

        refreshRestrictedHint()
    }

    private fun refreshRestrictedHint() {
        val overlayOk = Settings.canDrawOverlays(this)
        if (overlayOk) {
            binding.layoutRestrictedHint.visibility = View.GONE
            binding.tvRestrictedToggle.visibility = View.GONE
            return
        }
        binding.tvRestrictedToggle.visibility = View.VISIBLE
        binding.layoutRestrictedHint.visibility = if (restrictedHintExpanded) View.VISIBLE else View.GONE
        binding.tvRestrictedToggle.text = if (restrictedHintExpanded) {
            "Скрыть инструкцию"
        } else {
            "Доступ запрещён? Как разрешить"
        }
    }

    private fun hasMicPermission(): Boolean = ContextCompat.checkSelfPermission(
        this,
        Manifest.permission.RECORD_AUDIO,
    ) == PackageManager.PERMISSION_GRANTED

    private fun hasNotifPermission(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    } else {
        true
    }
}

package ru.onepe.voice

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import ru.onepe.voice.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: VoicePrefs

    private val audioPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        refreshPermissionUi()
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        refreshPermissionUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = VoicePrefs(this)
        binding.etServerUrl.setText(prefs.serverUrl)
        binding.tvDeviceInfo.text = DeviceIdentity.collect(prefs).displaySummary()

        binding.btnGrantMic.setOnClickListener {
            audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }

        binding.btnGrantOverlay.setOnClickListener {
            if (!Settings.canDrawOverlays(this)) {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName"),
                )
                startActivity(intent)
            }
        }

        binding.btnStart.setOnClickListener {
            if (!hasMicPermission()) {
                audioPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
                return@setOnClickListener
            }
            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "Разреши показ поверх других окон", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotifPermission()) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }

            val url = binding.etServerUrl.text.toString().trim()
            if (!url.startsWith("ws://") && !url.startsWith("wss://")) {
                Toast.makeText(this, "Адрес должен начинаться с ws:// или wss://", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            prefs.serverUrl = url

            val intent = Intent(this, VoiceOverlayService::class.java)
            ContextCompat.startForegroundService(this, intent)
            Toast.makeText(this, "Плашка запущена", Toast.LENGTH_SHORT).show()
        }

        binding.btnStop.setOnClickListener {
            stopService(Intent(this, VoiceOverlayService::class.java))
            Toast.makeText(this, "Войс остановлен", Toast.LENGTH_SHORT).show()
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
        refreshPermissionUi()
    }

    private fun refreshPermissionUi() {
        val micOk = hasMicPermission()
        val overlayOk = Settings.canDrawOverlays(this)
        binding.btnGrantMic.text = if (micOk) "Микрофон: разрешён" else "Разрешить микрофон"
        binding.btnGrantMic.isEnabled = !micOk
        binding.btnGrantOverlay.text = if (overlayOk) "Поверх окон: разрешено" else "Разрешить поверх окон"
        binding.btnGrantOverlay.isEnabled = !overlayOk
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

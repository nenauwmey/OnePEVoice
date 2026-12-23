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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import ru.onepe.voice.databinding.ActivityMainBinding

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: VoicePrefs
    private var waitingOverlayReturn = false
    private var restrictedHintExpanded = false
    private var showingPlayersTab = false
    private var segmentThumbAnim: SpringAnimation? = null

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
        WindowCompat.setDecorFitsSystemWindows(window, false)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.scrollMain) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        prefs = VoicePrefs(this)
        binding.tvVersionBadge.text = "v${BuildConfig.VERSION_NAME}"
        binding.tvDeviceInfo.text = DeviceIdentity.collect(prefs).displaySummary()

        FluidMotion.attachPressSpring(binding.btnStart, 0.96f)
        FluidMotion.attachPressSpring(binding.btnStop, 0.96f)
        FluidMotion.attachPressSpring(binding.rowMic, 0.98f)
        FluidMotion.attachPressSpring(binding.rowOverlay, 0.98f)
        FluidMotion.attachPressSpring(binding.rowNotif, 0.98f)
        FluidMotion.attachPressSpring(binding.btnOpenAppInfo, 0.96f)
        FluidMotion.attachPressSpring(binding.tabMainControl, 0.97f)
        FluidMotion.attachPressSpring(binding.tabMainPlayers, 0.97f)

        binding.segmentContainer.post {
            val w = (binding.segmentContainer.width - binding.segmentContainer.paddingStart - binding.segmentContainer.paddingEnd) / 2
            if (w > 0) {
                binding.viewMainSegmentThumb.layoutParams = binding.viewMainSegmentThumb.layoutParams.apply {
                    width = w
                }
            }
            applyMainTab(showingPlayersTab, animate = false)
        }
        binding.tabMainControl.setOnClickListener { applyMainTab(false, animate = true) }
        binding.tabMainPlayers.setOnClickListener { applyMainTab(true, animate = true) }

        FluidMotion.materializeIn(binding.cardHeader, fromOffsetY = 18f, fromScale = 0.96f)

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
        VoiceOverlayService.onLiveRosterChanged = {
            runOnUiThread { renderMainPlayers() }
        }
        refreshUi()
        renderMainPlayers()
    }

    override fun onPause() {
        VoiceOverlayService.onLiveRosterChanged = null
        super.onPause()
    }

    private fun applyMainTab(showPlayers: Boolean, animate: Boolean) {
        showingPlayersTab = showPlayers
        val segWidth = (binding.segmentContainer.width - binding.segmentContainer.paddingStart - binding.segmentContainer.paddingEnd) / 2f
        val targetX = if (showPlayers) segWidth else 0f
        if (animate && segWidth > 0f) {
            segmentThumbAnim?.cancel()
            segmentThumbAnim = SpringAnimation(binding.viewMainSegmentThumb, DynamicAnimation.TRANSLATION_X, targetX).apply {
                spring = SpringForce(targetX).apply {
                    dampingRatio = 0.82f
                    stiffness = 440f
                }
                start()
            }
        } else {
            binding.viewMainSegmentThumb.translationX = targetX
        }

        if (showPlayers) {
            binding.tabMainControl.setTextColor(Color.parseColor("#98A2B3"))
            binding.tabMainPlayers.setTextColor(Color.parseColor("#F5F7FA"))
            binding.layoutTabControl.visibility = View.GONE
            binding.layoutTabPlayers.visibility = View.VISIBLE
            if (animate) FluidMotion.materializeIn(binding.layoutTabPlayers, fromOffsetY = 16f, fromScale = 0.97f)
            renderMainPlayers()
        } else {
            binding.tabMainPlayers.setTextColor(Color.parseColor("#98A2B3"))
            binding.tabMainControl.setTextColor(Color.parseColor("#F5F7FA"))
            binding.layoutTabPlayers.visibility = View.GONE
            binding.layoutTabControl.visibility = View.VISIBLE
            if (animate) FluidMotion.materializeIn(binding.layoutTabControl, fromOffsetY = 16f, fromScale = 0.97f)
        }
    }

    private fun renderMainPlayers() {
        val roster = VoiceOverlayService.liveRoster
        val heads = VoiceOverlayService.liveHeads
        binding.tvPlayersCount.text = roster.size.toString()
        binding.tvPlayersEmpty.visibility = if (roster.isEmpty()) View.VISIBLE else View.GONE
        binding.layoutMainPlayers.removeAllViews()
        if (roster.isEmpty()) return
        for (player in roster) {
            val row = layoutInflater.inflate(R.layout.item_player, binding.layoutMainPlayers, false)
            VoiceOverlayService.bindPlayerRow(
                row = row,
                player = player,
                head = heads[player.uuid],
                volume = prefs.getPlayerVolume(player.uuid),
                onToggleMute = { uuid, muted ->
                    VoiceOverlayService.setPlayerMuted(uuid, muted)
                },
                onVolumeChange = { uuid, vol ->
                    prefs.setPlayerVolume(uuid, vol)
                    VoiceOverlayService.setPlayerVolume(uuid, vol)
                },
            )
            binding.layoutMainPlayers.addView(row)
        }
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

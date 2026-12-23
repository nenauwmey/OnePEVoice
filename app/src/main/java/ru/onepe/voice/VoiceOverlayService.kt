package ru.onepe.voice

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.dynamicanimation.animation.SpringAnimation
import java.lang.ref.WeakReference
import kotlin.math.abs

class VoiceOverlayService : Service(), VoiceClient.Listener {
    private lateinit var prefs: VoicePrefs
    private lateinit var windowManager: WindowManager
    private lateinit var audioEngine: SpatialAudioEngine
    private lateinit var voiceClient: VoiceClient

    private var pillView: View? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var groupPanel: View? = null
    private var groupParams: WindowManager.LayoutParams? = null

    private var statusDot: View? = null
    private var btnMic: ImageButton? = null
    private var btnDeafen: ImageButton? = null
    private var btnGroup: ImageButton? = null

    private var activeGroupId: String? = null
    private var activeGroupName: String? = null
    private var matchedLabel: String = "Ожидание входа..."
    private var lastGroups: List<GroupInfo> = emptyList()
    private var lastRoster: List<RosterPlayer> = emptyList()
    private var lastHeads: Map<String, Bitmap> = emptyMap()
    private var overlayPlayersTab = false
    private var isSpeaking = false
    private var mutedBeforeDeafen = false
    private var pendingPasswordGroupId: String? = null
    private var pendingPasswordGroupName: String? = null
    private var pillAnimX: SpringAnimation? = null
    private var pillAnimY: SpringAnimation? = null
    private var isRemovingPanel = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = VoicePrefs(this)
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager

        ensureNotificationChannel()
        startForeground(NOTIF_ID, buildNotification("Запуск OnePE Voice..."))

        audioEngine = SpatialAudioEngine(
            context = this,
            onCapturedFrame = { pcm -> voiceClient.sendAudioFrame(pcm) },
            onLocalSpeakingChanged = { speaking ->
                isSpeaking = speaking
                btnMic?.post { refreshButtons() }
            },
        ).apply {
            muted = prefs.muted
            deafened = prefs.deafened
        }

        voiceClient = VoiceClient(prefs, DeviceIdentity.collect(prefs), audioEngine, this)
        activeInstance = WeakReference(this)
        isRunning = true
        showPill()
        audioEngine.start()
        voiceClient.connect(VoicePrefs.SERVER_URL)
        UpdateChecker.checkAsync(this, notifyIfFound = true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        activeInstance = null
        liveRoster = emptyList()
        liveHeads = emptyMap()
        pillAnimX?.cancel()
        pillAnimY?.cancel()
        removeGroupPanel(immediate = true)
        pillView?.let { runCatching { windowManager.removeView(it) } }
        pillView = null
        voiceClient.disconnect()
        audioEngine.stop()
        super.onDestroy()
    }

    @SuppressLint("ClickableViewAccessibility", "InflateParams")
    private fun showPill() {
        val inflater = LayoutInflater.from(this)
        val view = inflater.inflate(R.layout.overlay_pill, null)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.overlayX
            y = prefs.overlayY
        }

        statusDot = view.findViewById(R.id.viewStatusDot)
        btnMic = view.findViewById(R.id.btnMic)
        btnDeafen = view.findViewById(R.id.btnDeafen)
        btnGroup = view.findViewById(R.id.btnGroup)

        btnMic?.let { FluidMotion.attachPressSpring(it, 0.90f) }
        btnDeafen?.let { FluidMotion.attachPressSpring(it, 0.90f) }
        btnGroup?.let { FluidMotion.attachPressSpring(it, 0.90f) }

        btnMic?.setOnClickListener {
            if (audioEngine.deafened) {
                audioEngine.deafened = false
                prefs.deafened = false
                audioEngine.muted = false
                prefs.muted = false
            } else {
                val next = !audioEngine.muted
                audioEngine.muted = next
                prefs.muted = next
            }
            voiceClient.sendState(audioEngine.muted, audioEngine.deafened)
            refreshButtons()
        }

        btnDeafen?.setOnClickListener {
            val next = !audioEngine.deafened
            if (next) {
                mutedBeforeDeafen = audioEngine.muted
                audioEngine.deafened = true
                audioEngine.muted = true
            } else {
                audioEngine.deafened = false
                audioEngine.muted = mutedBeforeDeafen
            }
            prefs.deafened = audioEngine.deafened
            prefs.muted = audioEngine.muted
            voiceClient.sendState(audioEngine.muted, audioEngine.deafened)
            refreshButtons()
        }

        btnGroup?.setOnClickListener {
            if (groupPanel != null) {
                removeGroupPanel()
            } else {
                voiceClient.requestGroups()
                showGroupPanel()
            }
        }

        val dragHandle = view.findViewById<View>(R.id.viewDragHandle)
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragged = false
        var tracker: VelocityTracker? = null

        dragHandle.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    pillAnimX?.cancel()
                    pillAnimY?.cancel()
                    tracker?.recycle()
                    tracker = VelocityTracker.obtain()?.apply { addMovement(ev) }
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    FluidMotion.springPillScale(view, true)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    tracker?.addMovement(ev)
                    val dx = (ev.rawX - downX).toInt()
                    val dy = (ev.rawY - downY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) dragged = true
                    params.x = startX + dx
                    params.y = startY + dy
                    runCatching { windowManager.updateViewLayout(view, params) }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    FluidMotion.springPillScale(view, false)
                    tracker?.addMovement(ev)
                    tracker?.computeCurrentVelocity(1000)
                    val vx = tracker?.xVelocity ?: 0f
                    val vy = tracker?.yVelocity ?: 0f
                    tracker?.recycle()
                    tracker = null

                    val dm = resources.displayMetrics
                    val margin = (dm.density * 14).toInt()
                    val pillW = view.width.coerceAtLeast((dm.density * 160).toInt())
                    val pillH = view.height.coerceAtLeast((dm.density * 48).toInt())
                    val maxX = (dm.widthPixels - pillW - margin).coerceAtLeast(margin)
                    val minY = (dm.density * 28).toInt()
                    val maxY = (dm.heightPixels - pillH - margin).coerceAtLeast(minY)

                    val projectedX = params.x + FluidMotion.project(vx, 0.994f)
                    val projectedY = (params.y + FluidMotion.project(vy, 0.994f)).toInt().coerceIn(minY, maxY)
                    val targetX = if (projectedX + pillW / 2f < dm.widthPixels / 2f) margin else maxX

                    val (ax, ay) = FluidMotion.springWindowTo(
                        windowManager = windowManager,
                        view = view,
                        params = params,
                        targetX = targetX,
                        targetY = projectedY,
                        velX = vx,
                        velY = vy,
                    ) {
                        prefs.overlayX = params.x
                        prefs.overlayY = params.y
                    }
                    pillAnimX = ax
                    pillAnimY = ay
                    true
                }
                else -> false
            }
        }

        refreshButtons()
        pillView = view
        pillParams = params
        windowManager.addView(view, params)
        FluidMotion.materializeIn(view, fromOffsetY = -16f, fromScale = 0.88f)
    }

    @SuppressLint("InflateParams")
    private fun showGroupPanel() {
        val inflater = LayoutInflater.from(this)
        val view = inflater.inflate(R.layout.overlay_groups, null)

        val params = WindowManager.LayoutParams(
            (resources.displayMetrics.density * 268).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            },
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (pillParams?.x ?: 24).coerceAtLeast(16)
            y = (pillParams?.y ?: 180) + (resources.displayMetrics.density * 56).toInt()
        }

        val btnClose = view.findViewById<View>(R.id.btnCloseGroups)
        FluidMotion.attachPressSpring(btnClose, 0.90f)
        btnClose.setOnClickListener { removeGroupPanel() }

        val btnLeave = view.findViewById<View>(R.id.btnLeaveGroup)
        FluidMotion.attachPressSpring(btnLeave, 0.96f)
        btnLeave.setOnClickListener {
            voiceClient.leaveGroup()
            activeGroupId = null
            activeGroupName = null
            refreshButtons()
            renderGroupList()
        }

        val tabGroups = view.findViewById<TextView>(R.id.tabOverlayGroups)
        val tabPlayers = view.findViewById<TextView>(R.id.tabOverlayPlayers)
        val boxGroups = view.findViewById<View>(R.id.containerOverlayGroups)
        val boxPlayers = view.findViewById<View>(R.id.containerOverlayPlayers)

        fun applyOverlayTab(showPlayers: Boolean) {
            overlayPlayersTab = showPlayers
            if (showPlayers) {
                tabGroups.background = null
                tabGroups.setTextColor(Color.parseColor("#98A2B3"))
                tabPlayers.setBackgroundResource(R.drawable.bg_liquid_segment_thumb)
                tabPlayers.setTextColor(Color.parseColor("#F5F7FA"))
                boxGroups.visibility = View.GONE
                boxPlayers.visibility = View.VISIBLE
                FluidMotion.materializeIn(boxPlayers, fromOffsetY = 12f, fromScale = 0.98f)
                renderOverlayPlayers()
            } else {
                tabPlayers.background = null
                tabPlayers.setTextColor(Color.parseColor("#98A2B3"))
                tabGroups.setBackgroundResource(R.drawable.bg_liquid_segment_thumb)
                tabGroups.setTextColor(Color.parseColor("#F5F7FA"))
                boxPlayers.visibility = View.GONE
                boxGroups.visibility = View.VISIBLE
                FluidMotion.materializeIn(boxGroups, fromOffsetY = 12f, fromScale = 0.98f)
                renderGroupList()
            }
        }

        FluidMotion.attachPressSpring(tabGroups, 0.96f)
        FluidMotion.attachPressSpring(tabPlayers, 0.96f)
        tabGroups.setOnClickListener { applyOverlayTab(false) }
        tabPlayers.setOnClickListener { applyOverlayTab(true) }

        val etName = view.findViewById<EditText>(R.id.etGroupName)
        val etPass = view.findViewById<EditText>(R.id.etGroupPassword)
        val btnCreate = view.findViewById<android.widget.Button>(R.id.btnCreateGroup)
        FluidMotion.attachPressSpring(btnCreate, 0.96f)
        btnCreate.setOnClickListener {
            val pendingId = pendingPasswordGroupId
            if (pendingId != null) {
                val pass = etPass.text.toString().trim()
                if (pass.isEmpty()) {
                    Toast.makeText(this, "Введи пароль группы", Toast.LENGTH_SHORT).show()
                    etPass.requestFocus()
                    return@setOnClickListener
                }
                voiceClient.joinGroup(pendingId, pass)
                pendingPasswordGroupId = null
                pendingPasswordGroupName = null
                etPass.setText("")
                etPass.hint = "Пароль (необязательно)"
                btnCreate.text = "Создать группу"
                return@setOnClickListener
            }

            val name = etName.text.toString().trim()
            if (name.isEmpty()) {
                Toast.makeText(this, "Введи название группы", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            voiceClient.createGroup(name, etPass.text.toString())
            etName.setText("")
            etPass.setText("")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                params.flags = params.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
                params.blurBehindRadius = 24
            }
        }

        groupPanel = view
        groupParams = params
        isRemovingPanel = false
        windowManager.addView(view, params)
        FluidMotion.materializeIn(view, fromOffsetY = -16f, fromScale = 0.92f)
        applyOverlayTab(overlayPlayersTab)
    }

    private fun removeGroupPanel(immediate: Boolean = false) {
        pendingPasswordGroupId = null
        pendingPasswordGroupName = null
        val panel = groupPanel ?: return
        if (immediate) {
            runCatching { windowManager.removeView(panel) }
            groupPanel = null
            groupParams = null
            isRemovingPanel = false
            return
        }
        if (isRemovingPanel) return
        isRemovingPanel = true
        FluidMotion.materializeOut(panel, toOffsetY = -14f, toScale = 0.92f) {
            runCatching { windowManager.removeView(panel) }
            if (groupPanel === panel) {
                groupPanel = null
                groupParams = null
            }
            isRemovingPanel = false
        }
    }

    private fun renderGroupList() {
        val panel = groupPanel ?: return
        panel.findViewById<TextView>(R.id.tvMatchedPlayer).text = matchedLabel
        val leaveBtn = panel.findViewById<View>(R.id.btnLeaveGroup)
        leaveBtn.visibility = if (activeGroupId != null) View.VISIBLE else View.GONE

        val container = panel.findViewById<LinearLayout>(R.id.layoutGroupItems)
        container.removeAllViews()
        val inflater = LayoutInflater.from(this)

        if (lastGroups.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Групп пока нет"
                setTextColor(Color.parseColor("#94A3B8"))
                textSize = 12f
                setPadding(8, 12, 8, 12)
            }
            container.addView(empty)
            return
        }

        val passInput = panel.findViewById<EditText>(R.id.etGroupPassword)
        val btnAction = panel.findViewById<android.widget.Button>(R.id.btnCreateGroup)
        for (group in lastGroups) {
            val row = inflater.inflate(R.layout.item_group, container, false)
            val isActive = group.id == activeGroupId
            val lock = if (group.hasPassword) " 🔒" else ""
            row.findViewById<TextView>(R.id.tvGroupTitle).text = "${group.name}$lock"
            row.findViewById<TextView>(R.id.tvGroupMeta).text =
                if (isActive) "${group.members} чел. · активна" else "${group.members} чел."
            row.alpha = if (isActive) 1f else 0.9f
            row.setOnClickListener {
                if (group.hasPassword) {
                    val typed = passInput.text.toString().trim()
                    if (typed.isEmpty()) {
                        pendingPasswordGroupId = group.id
                        pendingPasswordGroupName = group.name
                        passInput.hint = "Пароль для «${group.name}»"
                        btnAction.text = "Войти в «${group.name}»"
                        passInput.requestFocus()
                        Toast.makeText(this, "Введи пароль и нажми «Войти»", Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    voiceClient.joinGroup(group.id, typed)
                    pendingPasswordGroupId = null
                    pendingPasswordGroupName = null
                    passInput.setText("")
                    passInput.hint = "Пароль (необязательно)"
                    btnAction.text = "Создать группу"
                } else {
                    pendingPasswordGroupId = null
                    pendingPasswordGroupName = null
                    passInput.hint = "Пароль (необязательно)"
                    btnAction.text = "Создать группу"
                    voiceClient.joinGroup(group.id, "")
                }
            }
            container.addView(row)
        }
    }

    private fun refreshButtons() {
        val mic = btnMic ?: return
        val deafen = btnDeafen ?: return
        val group = btnGroup ?: return

        if (audioEngine.muted) {
            mic.setImageResource(R.drawable.ic_mic_off)
            mic.setBackgroundResource(R.drawable.bg_circle_red)
            FluidMotion.springPillScale(mic, false)
        } else {
            mic.setImageResource(R.drawable.ic_mic_on)
            mic.setBackgroundResource(
                if (isSpeaking) R.drawable.bg_circle_green else R.drawable.bg_circle_neutral,
            )
            FluidMotion.springPillScale(mic, isSpeaking)
        }

        if (audioEngine.deafened) {
            deafen.setImageResource(R.drawable.ic_sound_off)
            deafen.setBackgroundResource(R.drawable.bg_circle_red)
        } else {
            deafen.setImageResource(R.drawable.ic_sound_on)
            deafen.setBackgroundResource(R.drawable.bg_circle_neutral)
        }

        group.setBackgroundResource(
            if (activeGroupId != null) R.drawable.bg_circle_blue else R.drawable.bg_circle_neutral,
        )
    }

    override fun onStatus(status: VoiceClient.Status, detail: String) {
        val dotColor = when (status) {
            VoiceClient.Status.MATCHED -> Color.parseColor("#22C55E")
            VoiceClient.Status.CONNECTING -> Color.parseColor("#F59E0B")
            VoiceClient.Status.UNMATCHED -> Color.parseColor("#38BDF8")
            VoiceClient.Status.ERROR, VoiceClient.Status.DISCONNECTED -> Color.parseColor("#EF4444")
        }
        statusDot?.background?.setTint(dotColor)
        updateNotification(detail)
    }

    override fun onMatched(event: ServerEvent.Matched) {
        matchedLabel = "${event.name} (${event.platform})"
        activeGroupId = event.groupId
        activeGroupName = event.groupName
        refreshButtons()
        renderGroupList()
    }

    override fun onUnmatched(event: ServerEvent.Unmatched) {
        matchedLabel = if (event.reason == "ambiguous_device") {
            "Совпадений несколько: ${event.candidates.joinToString(", ")}"
        } else {
            "Игрок не найден по IP/устройству"
        }
        renderGroupList()
    }

    override fun onGroups(event: ServerEvent.Groups) {
        activeGroupId = event.activeGroupId
        lastGroups = event.items
        refreshButtons()
        renderGroupList()
    }

    override fun onRoster(players: List<RosterPlayer>, heads: Map<String, Bitmap>) {
        lastRoster = players
        lastHeads = heads
        liveRoster = players
        liveHeads = heads
        onLiveRosterChanged?.invoke()
        if (overlayPlayersTab) {
            renderOverlayPlayers()
        }
    }

    private fun renderOverlayPlayers() {
        val panel = groupPanel ?: return
        val container = panel.findViewById<LinearLayout>(R.id.layoutOverlayPlayers) ?: return
        container.removeAllViews()
        if (lastRoster.isEmpty()) {
            val empty = TextView(this).apply {
                text = "Нет игроков в войс-чате"
                setTextColor(Color.parseColor("#98A2B3"))
                textSize = 12f
                setPadding(8, 16, 8, 16)
            }
            container.addView(empty)
            return
        }
        val inflater = LayoutInflater.from(this)
        for (player in lastRoster) {
            val row = inflater.inflate(R.layout.item_player, container, false)
            bindPlayerRow(
                row = row,
                player = player,
                head = lastHeads[player.uuid],
                volume = prefs.getPlayerVolume(player.uuid),
                onToggleMute = { targetUuid, nextMute ->
                    voiceClient.setPlayerMuted(targetUuid, nextMute)
                },
                onVolumeChange = { targetUuid, vol ->
                    voiceClient.setPlayerVolume(targetUuid, vol)
                },
            )
            container.addView(row)
        }
    }

    override fun onError(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID,
            "OnePE Voice",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Голосовой чат поверх игры"
        }
        nm.createNotificationChannel(ch)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, VoiceOverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic_on)
            .setContentTitle("OnePE Voice")
            .setContentText(text)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Выключить", stopIntent)
            .build()
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    companion object {
        @Volatile
        var isRunning: Boolean = false
        @Volatile
        var liveRoster: List<RosterPlayer> = emptyList()
        @Volatile
        var liveHeads: Map<String, Bitmap> = emptyMap()
        @Volatile
        var onLiveRosterChanged: (() -> Unit)? = null
        private var activeInstance: WeakReference<VoiceOverlayService>? = null

        fun setPlayerMuted(uuid: String, muted: Boolean) {
            activeInstance?.get()?.voiceClient?.setPlayerMuted(uuid, muted)
        }

        fun setPlayerVolume(uuid: String, volume: Float) {
            activeInstance?.get()?.voiceClient?.setPlayerVolume(uuid, volume)
        }

        fun bindPlayerRow(
            row: View,
            player: RosterPlayer,
            head: Bitmap?,
            volume: Float,
            onToggleMute: (String, Boolean) -> Unit,
            onVolumeChange: (String, Float) -> Unit,
        ) {
            val ring = row.findViewById<View>(R.id.frameHeadRing)
            val ivHead = row.findViewById<ImageView>(R.id.ivPlayerHead)
            val tvName = row.findViewById<TextView>(R.id.tvPlayerName)
            val tvStatus = row.findViewById<TextView>(R.id.tvPlayerStatus)
            val btnMute = row.findViewById<ImageButton>(R.id.btnMutePlayer)
            val seekVol = row.findViewById<SeekBar>(R.id.seekPlayerVolume)
            val tvVol = row.findViewById<TextView>(R.id.tvPlayerVolume)

            tvName.text = player.name.ifBlank { "Игрок" }

            if (head != null) {
                ivHead.setImageBitmap(head)
            } else {
                ivHead.setImageResource(R.mipmap.ic_launcher_round)
            }

            ring.setBackgroundResource(
                when {
                    player.mutedByMe || player.serverMuted -> R.drawable.bg_circle_red
                    player.speaking -> R.drawable.bg_circle_green
                    else -> R.drawable.bg_circle_neutral
                },
            )

            val (statusText, statusColor) = when {
                player.mutedByMe -> "Замучен вами" to "#FF453A"
                player.serverMuted -> "Мут на сервере" to "#FF453A"
                player.deafened -> "Звук выключен" to "#FF9F0A"
                player.micMuted -> "Микрофон выкл." to "#98A2B3"
                player.speaking -> "Говорит сейчас" to "#30D158"
                player.inVoice -> "В голосовом чате" to "#64D2FF"
                else -> "В игре" to "#667085"
            }
            tvStatus.text = statusText
            tvStatus.setTextColor(Color.parseColor(statusColor))

            if (player.mutedByMe) {
                btnMute.setImageResource(R.drawable.ic_sound_off)
                btnMute.setBackgroundResource(R.drawable.bg_circle_red)
            } else {
                btnMute.setImageResource(R.drawable.ic_sound_on)
                btnMute.setBackgroundResource(R.drawable.bg_circle_neutral)
            }
            FluidMotion.attachPressSpring(btnMute, 0.88f)
            btnMute.setOnClickListener {
                onToggleMute(player.uuid, !player.mutedByMe)
            }

            val pct = (volume.coerceIn(0f, 2f) * 100f).toInt()
            seekVol.setOnSeekBarChangeListener(null)
            seekVol.progress = pct
            tvVol.text = "${pct}%"
            seekVol.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    tvVol.text = "${progress}%"
                    if (fromUser) {
                        onVolumeChange(player.uuid, progress / 100f)
                    }
                }
                override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                override fun onStopTrackingTouch(sb: SeekBar?) = Unit
            })
        }

        private const val CHANNEL_ID = "onepe_voice_channel"
        private const val NOTIF_ID = 1042
        const val ACTION_STOP = "ru.onepe.voice.STOP"
    }
}

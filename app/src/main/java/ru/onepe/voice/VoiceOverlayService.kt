package ru.onepe.voice

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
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
    private var isSpeaking = false
    private var mutedBeforeDeafen = false
    private var pendingPasswordGroupId: String? = null
    private var pendingPasswordGroupName: String? = null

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

        voiceClient = VoiceClient(DeviceIdentity.collect(prefs), audioEngine, this)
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
        removeGroupPanel()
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

        dragHandle.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX
                    downY = ev.rawY
                    startX = params.x
                    startY = params.y
                    dragged = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - downX).toInt()
                    val dy = (ev.rawY - downY).toInt()
                    if (abs(dx) > 4 || abs(dy) > 4) dragged = true
                    params.x = startX + dx
                    params.y = startY + dy
                    windowManager.updateViewLayout(view, params)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (dragged) {
                        prefs.overlayX = params.x
                        prefs.overlayY = params.y
                    }
                    true
                }
                else -> false
            }
        }

        refreshButtons()
        pillView = view
        pillParams = params
        windowManager.addView(view, params)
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

        view.findViewById<View>(R.id.btnCloseGroups).setOnClickListener { removeGroupPanel() }
        view.findViewById<View>(R.id.btnLeaveGroup).setOnClickListener {
            voiceClient.leaveGroup()
            activeGroupId = null
            activeGroupName = null
            refreshButtons()
            renderGroupList()
        }
        val etName = view.findViewById<EditText>(R.id.etGroupName)
        val etPass = view.findViewById<EditText>(R.id.etGroupPassword)
        val btnCreate = view.findViewById<android.widget.Button>(R.id.btnCreateGroup)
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

        groupPanel = view
        groupParams = params
        windowManager.addView(view, params)
        renderGroupList()
    }

    private fun removeGroupPanel() {
        pendingPasswordGroupId = null
        pendingPasswordGroupName = null
        groupPanel?.let { runCatching { windowManager.removeView(it) } }
        groupPanel = null
        groupParams = null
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
        } else {
            mic.setImageResource(R.drawable.ic_mic_on)
            mic.setBackgroundResource(
                if (isSpeaking) R.drawable.bg_circle_green else R.drawable.bg_circle_neutral,
            )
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
        private const val CHANNEL_ID = "onepe_voice_channel"
        private const val NOTIF_ID = 1042
        const val ACTION_STOP = "ru.onepe.voice.STOP"
    }
}

package ru.onepe.voice

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class VoiceClient(
    private val prefs: VoicePrefs,
    private val identity: DeviceIdentity,
    private val audioEngine: SpatialAudioEngine,
    private val listener: Listener,
) {
    interface Listener {
        fun onStatus(status: Status, detail: String)
        fun onMatched(event: ServerEvent.Matched)
        fun onUnmatched(event: ServerEvent.Unmatched)
        fun onGroups(event: ServerEvent.Groups)
        fun onRoster(players: List<RosterPlayer>, heads: Map<String, Bitmap>)
        fun onError(message: String)
    }

    private val headCache = ConcurrentHashMap<String, Bitmap>()
    @Volatile var lastRoster: List<RosterPlayer> = emptyList()
        private set

    enum class Status { DISCONNECTED, CONNECTING, MATCHED, UNMATCHED, ERROR }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    private val closedByUser = AtomicBoolean(false)
    @Volatile private var ws: WebSocket? = null
    @Volatile private var currentUrl: String = ""
    private var reconnectDelayMs = 2_000L

    fun connect(url: String) {
        currentUrl = url.trim()
        closedByUser.set(false)
        reconnectDelayMs = 2_000L
        openSocket()
    }

    fun disconnect() {
        closedByUser.set(true)
        mainHandler.removeCallbacksAndMessages(null)
        ws?.close(1000, "closed")
        ws = null
        mainHandler.post { listener.onStatus(Status.DISCONNECTED, "Отключено") }
    }

    fun sendState(muted: Boolean, deafened: Boolean) {
        sendJson(
            JSONObject()
                .put("type", "state")
                .put("muted", muted)
                .put("deafened", deafened),
        )
    }

    fun requestGroups() {
        sendJson(JSONObject().put("type", "group_list"))
    }

    fun createGroup(name: String, password: String?) {
        sendJson(
            JSONObject()
                .put("type", "group_create")
                .put("name", name.trim())
                .put("password", password?.trim().orEmpty()),
        )
    }

    fun joinGroup(groupId: String, password: String?) {
        sendJson(
            JSONObject()
                .put("type", "group_join")
                .put("groupId", groupId)
                .put("password", password?.trim().orEmpty()),
        )
    }

    fun leaveGroup() {
        sendJson(JSONObject().put("type", "group_leave"))
    }

    fun selectPlayer(name: String) {
        sendJson(JSONObject().put("type", "select_player").put("name", name))
    }

    fun setPlayerMuted(uuid: String, muted: Boolean) {
        if (uuid.isBlank()) return
        val next = prefs.mutedPlayers.toMutableSet()
        if (muted) next.add(uuid) else next.remove(uuid)
        prefs.mutedPlayers = next
        sendJson(
            JSONObject()
                .put("type", "mute_player")
                .put("uuid", uuid)
                .put("muted", muted),
        )
        val updated = lastRoster.map {
            if (it.uuid == uuid) it.copy(mutedByMe = muted) else it
        }
        lastRoster = updated
        mainHandler.post { listener.onRoster(updated, headCache) }
    }

    fun syncMutedPlayers() {
        val arr = JSONArray()
        for (u in prefs.mutedPlayers) arr.put(u)
        sendJson(JSONObject().put("type", "sync_muted_players").put("uuids", arr))
    }

    fun setPlayerVolume(uuid: String, volume: Float) {
        if (uuid.isBlank()) return
        prefs.setPlayerVolume(uuid, volume)
        applyVolumesToEngine(lastRoster)
    }

    private fun applyVolumesToEngine(roster: List<RosterPlayer>) {
        val volMap = HashMap<Int, Float>(roster.size)
        for (p in roster) {
            if (p.id >= 0) {
                volMap[p.id] = prefs.getPlayerVolume(p.uuid)
            }
        }
        audioEngine.updateSpeakerVolumes(volMap)
    }

    fun sendAudioFrame(pcm: ByteArray) {
        val socket = ws ?: return
        val packet = VoiceProtocol.encodeClientAudio(pcm)
        socket.send(packet.toByteString())
    }

    private fun sendJson(obj: JSONObject) {
        ws?.send(obj.toString())
    }

    private fun openSocket() {
        if (closedByUser.get() || currentUrl.isBlank()) return
        mainHandler.post { listener.onStatus(Status.CONNECTING, "Подключение...") }

        val req = runCatching { Request.Builder().url(currentUrl).build() }.getOrElse {
            mainHandler.post { listener.onStatus(Status.ERROR, "Неверный адрес сервера") }
            return
        }

        ws = http.newWebSocket(
            req,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    reconnectDelayMs = 2_000L
                    webSocket.send(identity.toHelloJson().toString())
                    webSocket.send(
                        JSONObject()
                            .put("type", "state")
                            .put("muted", audioEngine.muted)
                            .put("deafened", audioEngine.deafened)
                            .toString(),
                    )
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    when (val ev = VoiceProtocol.parseServerEvent(text)) {
                        is ServerEvent.Matched -> {
                            syncMutedPlayers()
                            mainHandler.post {
                                listener.onMatched(ev)
                                listener.onStatus(Status.MATCHED, "${ev.name} · ${ev.platform}")
                            }
                        }
                        is ServerEvent.Unmatched -> {
                            mainHandler.post {
                                listener.onUnmatched(ev)
                                val msg = if (ev.reason == "ambiguous_device") {
                                    "Найдено несколько игроков"
                                } else {
                                    "Зайди на сервер с этого устройства"
                                }
                                listener.onStatus(Status.UNMATCHED, msg)
                            }
                        }
                        is ServerEvent.Positions -> {
                            audioEngine.updatePositions(ev.maxDistance, ev.self, ev.peers)
                            val localMuted = prefs.mutedPlayers
                            val enriched = ev.roster.map { player ->
                                if (player.headPng != null) {
                                    runCatching {
                                        BitmapFactory.decodeByteArray(player.headPng, 0, player.headPng.size)
                                    }.getOrNull()?.let { bmp ->
                                        headCache[player.uuid] = bmp
                                    }
                                }
                                if (player.mutedByMe || localMuted.contains(player.uuid)) {
                                    player.copy(mutedByMe = player.mutedByMe || localMuted.contains(player.uuid))
                                } else {
                                    player
                                }
                            }
                            lastRoster = enriched
                            applyVolumesToEngine(enriched)
                            mainHandler.post { listener.onRoster(enriched, headCache) }
                        }
                        is ServerEvent.Groups -> {
                            mainHandler.post { listener.onGroups(ev) }
                        }
                        is ServerEvent.Error -> {
                            mainHandler.post { listener.onError(ev.message) }
                        }
                        null -> Unit
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val frame = VoiceProtocol.decodeServerAudio(bytes.toByteArray()) ?: return
                    audioEngine.enqueueRemote(frame)
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    scheduleReconnect("Отключено")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    scheduleReconnect(t.message ?: "Ошибка сети")
                }
            },
        )
    }

    private fun scheduleReconnect(reason: String) {
        ws = null
        if (closedByUser.get()) return
        mainHandler.post { listener.onStatus(Status.DISCONNECTED, "Повтор: $reason") }
        val delay = reconnectDelayMs
        reconnectDelayMs = (reconnectDelayMs * 2).coerceAtMost(12_000L)
        mainHandler.postDelayed({ openSocket() }, delay)
    }
}

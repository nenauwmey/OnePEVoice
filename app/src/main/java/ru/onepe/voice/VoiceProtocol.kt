package ru.onepe.voice

import android.util.Base64
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder

object VoiceProtocol {
    const val SAMPLE_RATE = 48_000
    const val FRAME_SAMPLES = 960 // 20 ms
    const val FRAME_BYTES = FRAME_SAMPLES * 2 // PCM16 mono = 1920 bytes

    const val BIN_CLIENT_AUDIO: Byte = 0x01
    const val BIN_SERVER_AUDIO: Byte = 0x02
    const val BIN_SERVER_OPUS: Byte = 0x03

    const val FLAG_GROUP: Int = 0x01
    const val FLAG_WHISPER: Int = 0x02

    fun encodeClientAudio(pcm: ByteArray, whisper: Boolean = false): ByteArray {
        val out = ByteArray(2 + FRAME_BYTES)
        out[0] = BIN_CLIENT_AUDIO
        out[1] = if (whisper) FLAG_WHISPER.toByte() else 0
        val copyLen = minOf(pcm.size, FRAME_BYTES)
        System.arraycopy(pcm, 0, out, 2, copyLen)
        return out
    }

    fun decodeServerAudio(bytes: ByteArray): ServerAudioFrame? {
        if (bytes.isEmpty()) return null
        return when (bytes[0]) {
            BIN_SERVER_OPUS -> {
                if (bytes.size < 8 + 1) return null
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                buf.get() // type
                val speakerId = buf.int
                val flags = buf.get().toInt() and 0xFF
                val seq = buf.short.toInt() and 0xFFFF
                val opus = ByteArray(bytes.size - 8)
                buf.get(opus)
                ServerAudioFrame(
                    speakerId = speakerId,
                    isGroup = (flags and FLAG_GROUP) != 0,
                    isWhisper = (flags and FLAG_WHISPER) != 0,
                    seq = seq,
                    opus = opus,
                )
            }
            BIN_SERVER_AUDIO -> {
                if (bytes.size < 6 + 2) return null
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                buf.get() // type
                val speakerId = buf.int
                val flags = buf.get().toInt() and 0xFF
                val pcmLen = minOf(bytes.size - 6, FRAME_BYTES)
                val pcm = ByteArray(pcmLen)
                buf.get(pcm)
                ServerAudioFrame(
                    speakerId = speakerId,
                    isGroup = (flags and FLAG_GROUP) != 0,
                    isWhisper = (flags and FLAG_WHISPER) != 0,
                    pcm = pcm,
                )
            }
            else -> null
        }
    }

    fun parseServerEvent(text: String): ServerEvent? {
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return null
        return when (json.optString("type")) {
            "matched" -> ServerEvent.Matched(
                uuid = json.optString("uuid"),
                name = json.optString("name"),
                platform = json.optString("platform"),
                device = json.optString("device"),
                groupId = json.optString("groupId").ifBlank { null },
                groupName = json.optString("groupName").ifBlank { null },
            )
            "unmatched" -> {
                val arr = json.optJSONArray("candidates")
                val candidates = buildList {
                    if (arr != null) {
                        for (i in 0 until arr.length()) add(arr.optString(i))
                    }
                }
                ServerEvent.Unmatched(
                    reason = json.optString("reason"),
                    candidates = candidates,
                )
            }
            "positions" -> {
                val selfObj = json.optJSONObject("self")
                val selfPos = if (selfObj != null) {
                    Vec3Yaw(
                        x = selfObj.optDouble("x", 0.0),
                        y = selfObj.optDouble("y", 0.0),
                        z = selfObj.optDouble("z", 0.0),
                        yaw = selfObj.optDouble("yaw", 0.0),
                    )
                } else {
                    Vec3Yaw(0.0, 0.0, 0.0, 0.0)
                }
                val peersArr = json.optJSONArray("peers")
                val peers = mutableMapOf<Int, PeerPos>()
                if (peersArr != null) {
                    for (i in 0 until peersArr.length()) {
                        val p = peersArr.optJSONObject(i) ?: continue
                        val id = p.optInt("id", -1)
                        if (id >= 0) {
                            peers[id] = PeerPos(
                                id = id,
                                name = p.optString("name"),
                                x = p.optDouble("x", 0.0),
                                y = p.optDouble("y", 0.0),
                                z = p.optDouble("z", 0.0),
                                inGroup = p.optBoolean("group", false),
                            )
                        }
                    }
                }
                val rosterArr = json.optJSONArray("roster")
                val roster = buildList {
                    if (rosterArr != null) {
                        for (i in 0 until rosterArr.length()) {
                            val r = rosterArr.optJSONObject(i) ?: continue
                            val ruuid = r.optString("uuid")
                            if (ruuid.isBlank()) continue
                            val headB64 = r.optString("head")
                            val headBytes = if (headB64.isNotBlank()) {
                                runCatching { Base64.decode(headB64, Base64.DEFAULT) }.getOrNull()
                            } else {
                                null
                            }
                            add(
                                RosterPlayer(
                                    uuid = ruuid,
                                    id = r.optInt("id", 0),
                                    name = r.optString("name"),
                                    speaking = r.optBoolean("speaking", false),
                                    inVoice = r.optBoolean("inVoice", false),
                                    micMuted = r.optBoolean("micMuted", false),
                                    deafened = r.optBoolean("deafened", false),
                                    serverMuted = r.optBoolean("serverMuted", false),
                                    mutedByMe = r.optBoolean("mutedByMe", false),
                                    group = r.optBoolean("group", false),
                                    headPng = headBytes,
                                ),
                            )
                        }
                    }
                }
                ServerEvent.Positions(
                    maxDistance = json.optDouble("maxDistance", 48.0).coerceAtLeast(1.0),
                    self = selfPos,
                    peers = peers,
                    roster = roster,
                )
            }
            "groups" -> {
                val arr = json.optJSONArray("items")
                val items = buildList {
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val g = arr.optJSONObject(i) ?: continue
                            add(
                                GroupInfo(
                                    id = g.optString("id"),
                                    name = g.optString("name"),
                                    hasPassword = g.optBoolean("hasPassword", false),
                                    members = g.optInt("members", 0),
                                ),
                            )
                        }
                    }
                }
                ServerEvent.Groups(
                    activeGroupId = json.optString("activeGroupId").ifBlank { null },
                    items = items,
                )
            }
            "error" -> ServerEvent.Error(json.optString("message", "Ошибка сервера"))
            else -> null
        }
    }
}

data class ServerAudioFrame(
    val speakerId: Int,
    val isGroup: Boolean,
    val isWhisper: Boolean,
    val pcm: ByteArray = EMPTY_BYTES,
    val seq: Int = -1,
    val opus: ByteArray? = null,
) {
    companion object {
        private val EMPTY_BYTES = ByteArray(0)
    }
}

data class Vec3Yaw(
    val x: Double,
    val y: Double,
    val z: Double,
    val yaw: Double,
)

data class PeerPos(
    val id: Int,
    val name: String,
    val x: Double,
    val y: Double,
    val z: Double,
    val inGroup: Boolean,
)

data class GroupInfo(
    val id: String,
    val name: String,
    val hasPassword: Boolean,
    val members: Int,
)

data class RosterPlayer(
    val uuid: String,
    val id: Int,
    val name: String,
    val speaking: Boolean,
    val inVoice: Boolean,
    val micMuted: Boolean,
    val deafened: Boolean,
    val serverMuted: Boolean,
    val mutedByMe: Boolean,
    val group: Boolean,
    val headPng: ByteArray?,
)

sealed interface ServerEvent {
    data class Matched(
        val uuid: String,
        val name: String,
        val platform: String,
        val device: String,
        val groupId: String?,
        val groupName: String?,
    ) : ServerEvent

    data class Unmatched(
        val reason: String,
        val candidates: List<String>,
    ) : ServerEvent

    data class Positions(
        val maxDistance: Double,
        val self: Vec3Yaw,
        val peers: Map<Int, PeerPos>,
        val roster: List<RosterPlayer>,
    ) : ServerEvent

    data class Groups(
        val activeGroupId: String?,
        val items: List<GroupInfo>,
    ) : ServerEvent

    data class Error(val message: String) : ServerEvent
}

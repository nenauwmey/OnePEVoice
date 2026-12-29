package ru.onepe.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import io.github.jaredmdobson.concentus.OpusDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Чистый голосовой движок без эха и перегруза:
 * - AudioManager.MODE_IN_COMMUNICATION + авто-громкая связь при отсутствии наушников;
 * - аппаратные AEC + NS (БЕЗ AGC, который разгоняет эхо и фоновый шум);
 * - программный HPF (~100 Гц) от гула, ветра и ударов по столу;
 * - адаптивный шумодав (noise floor + плавный gate + echo-ducking);
 * - джиттер-буфер с pre-roll (2 фрейма) и WRITE_BLOCKING без щелчков и рывков;
 * - 3D-затухание и панорама L/R по yaw игрока (в группах — 100%).
 */
class SpatialAudioEngine(
    private val context: Context,
    private val onCapturedFrame: (ByteArray) -> Unit,
    private val onLocalSpeakingChanged: (Boolean) -> Unit,
) {
    private val running = AtomicBoolean(false)
    @Volatile var muted: Boolean = false
    @Volatile var deafened: Boolean = false

    @Volatile private var maxDistance: Double = 48.0
    @Volatile private var selfPos: Vec3Yaw = Vec3Yaw(0.0, 0.0, 0.0, 0.0)
    @Volatile private var lastRemotePlayMs: Long = 0L
    private val peerPositions = ConcurrentHashMap<Int, PeerPos>()
    private val speakerVolumes = ConcurrentHashMap<Int, Float>()
    private val speakerQueues = ConcurrentHashMap<Int, LinkedBlockingQueue<ServerAudioFrame>>()
    private val speakerPrimed = ConcurrentHashMap<Int, Boolean>()
    private val speakerDecoders = ConcurrentHashMap<Int, OpusDecoder>()
    private val speakerUnderruns = ConcurrentHashMap<Int, Int>()
    private val speakerLastFlags = ConcurrentHashMap<Int, Pair<Boolean, Boolean>>()

    private var recordThread: Thread? = null
    private var playThread: Thread? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var savedAudioMode: Int = AudioManager.MODE_NORMAL
    private var savedSpeakerphone: Boolean = false

    fun updatePositions(maxDist: Double, self: Vec3Yaw, peers: Map<Int, PeerPos>) {
        maxDistance = maxDist
        selfPos = self
        peerPositions.clear()
        peerPositions.putAll(peers)
    }

    fun updateSpeakerVolumes(volumes: Map<Int, Float>) {
        speakerVolumes.clear()
        speakerVolumes.putAll(volumes)
    }

    fun enqueueRemote(frame: ServerAudioFrame) {
        if (deafened || !running.get()) return
        val q = speakerQueues.getOrPut(frame.speakerId) { LinkedBlockingQueue(MAX_QUEUE_FRAMES) }
        while (q.remainingCapacity() == 0) {
            q.poll()
        }
        q.offer(frame)
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null) {
            savedAudioMode = am.mode
            @Suppress("DEPRECATION")
            savedSpeakerphone = am.isSpeakerphoneOn
            runCatching {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                val hasHeadset = hasExternalAudioOutput(am)
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = !hasHeadset
            }
        }
        recordThread = Thread(::captureLoop, "OnePEVoice-Record").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        playThread = Thread(::playbackLoop, "OnePEVoice-Play").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        recordThread?.interrupt()
        playThread?.interrupt()
        recordThread = null
        playThread = null
        speakerQueues.clear()
        speakerPrimed.clear()
        speakerDecoders.clear()
        speakerUnderruns.clear()
        speakerLastFlags.clear()
        runCatching { aec?.release() }
        runCatching { ns?.release() }
        aec = null
        ns = null
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am != null) {
            runCatching {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = savedSpeakerphone
                am.mode = savedAudioMode
            }
        }
    }

    private fun hasExternalAudioOutput(am: AudioManager): Boolean {
        val devices = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        return devices.any {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
        }
    }

    @SuppressLint("MissingPermission")
    private fun captureLoop() {
        val minBuf = AudioRecord.getMinBufferSize(
            VoiceProtocol.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(VoiceProtocol.FRAME_BYTES * 4)

        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                VoiceProtocol.SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf,
            )
        }.getOrNull() ?: return

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            recorder.release()
            return
        }

        // Только AEC + NS. AGC намеренно выключен — он задирает эхо и шум в тишине.
        val sessionId = recorder.audioSessionId
        if (AcousticEchoCanceler.isAvailable()) {
            aec = runCatching { AcousticEchoCanceler.create(sessionId)?.apply { enabled = true } }.getOrNull()
        }
        if (NoiseSuppressor.isAvailable()) {
            ns = runCatching { NoiseSuppressor.create(sessionId)?.apply { enabled = true } }.getOrNull()
        }

        val frameBuf = ByteArray(VoiceProtocol.FRAME_BYTES)
        val processed = ByteArray(VoiceProtocol.FRAME_BYTES)
        val samples = FloatArray(VoiceProtocol.FRAME_SAMPLES)

        // 1-pole high-pass filter (~100 Hz at 48 kHz)
        var hpPrevX = 0f
        var hpPrevY = 0f
        val hpAlpha = 0.987f

        var noiseFloor = 240.0
        var gateGain = 0f
        var hangoverFrames = 0
        var lastSpeaking = false

        try {
            recorder.startRecording()
            while (running.get() && !Thread.currentThread().isInterrupted) {
                var read = 0
                while (read < frameBuf.size && running.get()) {
                    val n = recorder.read(frameBuf, read, frameBuf.size - read)
                    if (n <= 0) break
                    read += n
                }
                if (read < frameBuf.size) continue

                if (muted || deafened) {
                    if (lastSpeaking) {
                        lastSpeaking = false
                        onLocalSpeakingChanged(false)
                    }
                    hangoverFrames = 0
                    gateGain = 0f
                    continue
                }

                val inBuf = ByteBuffer.wrap(frameBuf).order(ByteOrder.LITTLE_ENDIAN)
                var sumSq = 0.0
                for (i in 0 until VoiceProtocol.FRAME_SAMPLES) {
                    val x = inBuf.short.toFloat()
                    val y = hpAlpha * (hpPrevY + x - hpPrevX)
                    hpPrevX = x
                    hpPrevY = y
                    samples[i] = y
                    sumSq += (y * y).toDouble()
                }
                val rms = sqrt(sumSq / VoiceProtocol.FRAME_SAMPLES)

                val isPlayingRemote = (System.currentTimeMillis() - lastRemotePlayMs) < ECHO_DUCK_WINDOW_MS
                if (!lastSpeaking && rms < noiseFloor * 1.8) {
                    noiseFloor = (noiseFloor * 0.96 + rms * 0.04).coerceIn(140.0, 950.0)
                }

                val baseThreshold = maxOf(VAD_BASE_RMS, noiseFloor * 2.4)
                val threshold = if (isPlayingRemote) baseThreshold * ECHO_DUCK_MULTIPLIER else baseThreshold

                val triggered = rms >= threshold
                val active = triggered || hangoverFrames > 0
                if (triggered) {
                    hangoverFrames = VAD_HANGOVER_FRAMES
                } else if (hangoverFrames > 0) {
                    hangoverFrames--
                }

                if (active != lastSpeaking) {
                    lastSpeaking = active
                    onLocalSpeakingChanged(active)
                }

                val targetGain = if (active) 1.0f else 0.0f
                if (active || gateGain > 0.02f) {
                    val outBuf = ByteBuffer.wrap(processed).order(ByteOrder.LITTLE_ENDIAN)
                    val step = if (targetGain > gateGain) 0.45f else 0.14f
                    for (i in 0 until VoiceProtocol.FRAME_SAMPLES) {
                        gateGain += (targetGain - gateGain) * step
                        val s = softLimit(samples[i] * MIC_GAIN * gateGain)
                        outBuf.putShort(s.toInt().coerceIn(-32767, 32767).toShort())
                    }
                    onCapturedFrame(processed.copyOf())
                }
            }
        } finally {
            if (lastSpeaking) onLocalSpeakingChanged(false)
            runCatching { recorder.stop() }
            recorder.release()
        }
    }

    private fun playbackLoop() {
        val stereoFrameBytes = VoiceProtocol.FRAME_SAMPLES * 2 * 2
        val minBuf = AudioTrack.getMinBufferSize(
            VoiceProtocol.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(stereoFrameBytes * 4)

        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(VoiceProtocol.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(minBuf * 2)
                .build()
        }.getOrNull() ?: return

        val mixL = FloatArray(VoiceProtocol.FRAME_SAMPLES)
        val mixR = FloatArray(VoiceProtocol.FRAME_SAMPLES)
        val decodeBuf = ShortArray(VoiceProtocol.FRAME_SAMPLES)
        val outBytes = ByteArray(stereoFrameBytes)
        val silenceBytes = ByteArray(stereoFrameBytes)
        val outBuf = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)

        try {
            track.play()
            while (running.get() && !Thread.currentThread().isInterrupted) {
                if (deafened || speakerQueues.isEmpty()) {
                    track.write(silenceBytes, 0, silenceBytes.size, AudioTrack.WRITE_BLOCKING)
                    continue
                }

                mixL.fill(0f)
                mixR.fill(0f)
                var hasAny = false

                val self = selfPos
                val maxDist = maxDistance

                val it = speakerQueues.entries.iterator()
                while (it.hasNext()) {
                    val (speakerId, queue) = it.next()
                    val primed = speakerPrimed[speakerId] == true
                    if (!primed) {
                        if (queue.size < JITTER_PREROLL_FRAMES) continue
                        speakerPrimed[speakerId] = true
                        speakerUnderruns[speakerId] = 0
                    }

                    val frame = queue.poll()
                    val isGroup: Boolean
                    val isWhisper: Boolean
                    val sampleCount: Int

                    if (frame == null) {
                        val decoder = speakerDecoders[speakerId]
                        val misses = (speakerUnderruns[speakerId] ?: 0) + 1
                        if (decoder != null && misses <= MAX_CONSECUTIVE_PLC) {
                            speakerUnderruns[speakerId] = misses
                            val flags = speakerLastFlags[speakerId] ?: (false to false)
                            isGroup = flags.first
                            isWhisper = flags.second
                            sampleCount = runCatching {
                                decoder.decode(null, 0, 0, decodeBuf, 0, VoiceProtocol.FRAME_SAMPLES, false)
                            }.getOrDefault(0)
                            if (sampleCount <= 0) continue
                        } else {
                            speakerPrimed.remove(speakerId)
                            speakerUnderruns.remove(speakerId)
                            speakerLastFlags.remove(speakerId)
                            speakerDecoders.remove(speakerId)
                            if (queue.isEmpty()) it.remove()
                            continue
                        }
                    } else {
                        speakerUnderruns[speakerId] = 0
                        isGroup = frame.isGroup
                        isWhisper = frame.isWhisper
                        speakerLastFlags[speakerId] = isGroup to isWhisper

                        val opus = frame.opus
                        if (opus != null) {
                            val decoder = speakerDecoders.getOrPut(speakerId) {
                                OpusDecoder(VoiceProtocol.SAMPLE_RATE, 1)
                            }
                            sampleCount = runCatching {
                                decoder.decode(opus, 0, opus.size, decodeBuf, 0, VoiceProtocol.FRAME_SAMPLES, false)
                            }.getOrDefault(0)
                            if (sampleCount <= 0) continue
                        } else {
                            val inBuf = ByteBuffer.wrap(frame.pcm).order(ByteOrder.LITTLE_ENDIAN)
                            sampleCount = minOf(VoiceProtocol.FRAME_SAMPLES, frame.pcm.size / 2)
                            for (i in 0 until sampleCount) {
                                decodeBuf[i] = inBuf.short
                            }
                        }
                    }

                    val userVol = (speakerVolumes[speakerId] ?: 1.0f).coerceIn(0f, 2f)
                    val (rawL, rawR) = if (isGroup) {
                        1f to 1f
                    } else {
                        computeSpatialGain(self, peerPositions[speakerId], maxDist, isWhisper)
                    }
                    val gainL = rawL * userVol
                    val gainR = rawR * userVol
                    if (gainL <= 0.001f && gainR <= 0.001f) continue

                    val n = minOf(VoiceProtocol.FRAME_SAMPLES, sampleCount)
                    for (i in 0 until n) {
                        val s = decodeBuf[i].toFloat() / 32768f
                        mixL[i] += s * gainL
                        mixR[i] += s * gainR
                    }
                    hasAny = true
                }

                if (hasAny) {
                    lastRemotePlayMs = System.currentTimeMillis()
                    outBuf.clear()
                    for (i in 0 until VoiceProtocol.FRAME_SAMPLES) {
                        val l = (mixL[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                        val r = (mixR[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                        outBuf.putShort(l)
                        outBuf.putShort(r)
                    }
                    track.write(outBytes, 0, outBytes.size, AudioTrack.WRITE_BLOCKING)
                } else {
                    track.write(silenceBytes, 0, silenceBytes.size, AudioTrack.WRITE_BLOCKING)
                }
            }
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }

    private fun computeSpatialGain(
        self: Vec3Yaw,
        peer: PeerPos?,
        maxDist: Double,
        whisper: Boolean,
    ): Pair<Float, Float> {
        if (peer == null) return 0.75f to 0.75f
        val dx = peer.x - self.x
        val dy = peer.y - self.y
        val dz = peer.z - self.z
        val dist = sqrt(dx * dx + dy * dy + dz * dz)
        val effectiveMax = if (whisper) maxDist * 0.25 else maxDist
        if (dist >= effectiveMax) return 0f to 0f

        val linear = (1.0 - dist / effectiveMax).coerceIn(0.0, 1.0)
        val attenuation = linear.pow(1.4).toFloat()

        val yawRad = Math.toRadians(self.yaw)
        val rightX = -cos(yawRad)
        val rightZ = -sin(yawRad)
        val horiz = sqrt(dx * dx + dz * dz)
        val pan = if (horiz > 0.25) {
            ((dx * rightX + dz * rightZ) / horiz).coerceIn(-1.0, 1.0).toFloat()
        } else {
            0f
        }
        val gainL = attenuation * ((1f - pan) * 0.5f + 0.5f).coerceIn(0.35f, 1f)
        val gainR = attenuation * ((1f + pan) * 0.5f + 0.5f).coerceIn(0.35f, 1f)
        return gainL to gainR
    }

    private fun softLimit(x: Float): Float {
        val threshold = 24000f
        val ax = abs(x)
        if (ax <= threshold) return x
        val sign = if (x >= 0f) 1f else -1f
        val over = (ax - threshold) / (32767f - threshold)
        val compressed = threshold + (32767f - threshold) * (over / (1f + over))
        return sign * compressed
    }

    companion object {
        private const val MIC_GAIN = 1.65f // баланс между v1.0.4 (тихо) и v1.0.5 (эхо)
        private const val VAD_BASE_RMS = 470.0
        private const val VAD_HANGOVER_FRAMES = 10 // ~200 мс
        private const val ECHO_DUCK_WINDOW_MS = 180L
        private const val ECHO_DUCK_MULTIPLIER = 2.8
        private const val JITTER_PREROLL_FRAMES = 3 // 60 мс pre-roll
        private const val MAX_QUEUE_FRAMES = 15 // 300 мс макс. буфер
        private const val MAX_CONSECUTIVE_PLC = 3 // до 60 мс скрытия потерь Opus PLC
    }
}

package ru.onepe.voice

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Низколатентный аудиодвижок:
 * - захват 48 kHz mono PCM16, фреймы по 20 мс (960 сэмплов / 1920 байт);
 * - простой VAD по RMS, чтобы не гнать тишину в сеть;
 * - воспроизведение стерео AudioTrack с микшированием говорящих;
 * - 3D-затухание по дистанции и панорама L/R по yaw игрока (для группового звука — 100% без затухания).
 */
class SpatialAudioEngine(
    private val onCapturedFrame: (ByteArray) -> Unit,
    private val onLocalSpeakingChanged: (Boolean) -> Unit,
) {
    private val running = AtomicBoolean(false)
    @Volatile var muted: Boolean = false
    @Volatile var deafened: Boolean = false

    @Volatile private var maxDistance: Double = 48.0
    @Volatile private var selfPos: Vec3Yaw = Vec3Yaw(0.0, 0.0, 0.0, 0.0)
    private val peerPositions = ConcurrentHashMap<Int, PeerPos>()
    private val speakerQueues = ConcurrentHashMap<Int, LinkedBlockingQueue<ServerAudioFrame>>()

    private var recordThread: Thread? = null
    private var playThread: Thread? = null
    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null

    fun updatePositions(maxDist: Double, self: Vec3Yaw, peers: Map<Int, PeerPos>) {
        maxDistance = maxDist
        selfPos = self
        peerPositions.clear()
        peerPositions.putAll(peers)
    }

    fun enqueueRemote(frame: ServerAudioFrame) {
        if (deafened || !running.get()) return
        val q = speakerQueues.getOrPut(frame.speakerId) { LinkedBlockingQueue(12) }
        while (q.remainingCapacity() == 0) {
            q.poll() // сброс старых кадров при джиттере
        }
        q.offer(frame)
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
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
        runCatching { aec?.release() }
        runCatching { ns?.release() }
        aec = null
        ns = null
    }

    @SuppressLint("MissingPermission")
    private fun captureLoop() {
        val minBuf = AudioRecord.getMinBufferSize(
            VoiceProtocol.SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(VoiceProtocol.FRAME_BYTES * 2)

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

        val sessionId = recorder.audioSessionId
        if (AcousticEchoCanceler.isAvailable()) {
            aec = runCatching { AcousticEchoCanceler.create(sessionId)?.apply { enabled = true } }.getOrNull()
        }
        if (NoiseSuppressor.isAvailable()) {
            ns = runCatching { NoiseSuppressor.create(sessionId)?.apply { enabled = true } }.getOrNull()
        }

        val frameBuf = ByteArray(VoiceProtocol.FRAME_BYTES)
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

                if (muted) {
                    if (lastSpeaking) {
                        lastSpeaking = false
                        onLocalSpeakingChanged(false)
                    }
                    hangoverFrames = 0
                    continue
                }

                val rms = computeRms(frameBuf)
                val active = rms >= VAD_RMS_THRESHOLD || hangoverFrames > 0
                if (rms >= VAD_RMS_THRESHOLD) {
                    hangoverFrames = VAD_HANGOVER_FRAMES
                } else if (hangoverFrames > 0) {
                    hangoverFrames--
                }

                if (active != lastSpeaking) {
                    lastSpeaking = active
                    onLocalSpeakingChanged(active)
                }
                if (active) {
                    onCapturedFrame(frameBuf.copyOf())
                }
            }
        } finally {
            if (lastSpeaking) onLocalSpeakingChanged(false)
            runCatching { recorder.stop() }
            recorder.release()
        }
    }

    private fun playbackLoop() {
        val stereoFrameBytes = VoiceProtocol.FRAME_SAMPLES * 2 * 2 // L+R PCM16
        val minBuf = AudioTrack.getMinBufferSize(
            VoiceProtocol.SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(stereoFrameBytes * 2)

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
                .setBufferSizeInBytes(minBuf)
                .build()
        }.getOrNull() ?: return

        val mixL = FloatArray(VoiceProtocol.FRAME_SAMPLES)
        val mixR = FloatArray(VoiceProtocol.FRAME_SAMPLES)
        val outBytes = ByteArray(stereoFrameBytes)
        val outBuf = ByteBuffer.wrap(outBytes).order(ByteOrder.LITTLE_ENDIAN)
        val frameMs = 20L

        try {
            track.play()
            while (running.get() && !Thread.currentThread().isInterrupted) {
                val t0 = System.nanoTime()
                if (deafened || speakerQueues.isEmpty()) {
                    Thread.sleep(frameMs)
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
                    val frame = queue.poll()
                    if (frame == null) {
                        if (queue.isEmpty()) it.remove()
                        continue
                    }

                    val (gainL, gainR) = if (frame.isGroup) {
                        1f to 1f
                    } else {
                        computeSpatialGain(self, peerPositions[speakerId], maxDist, frame.isWhisper)
                    }
                    if (gainL <= 0.001f && gainR <= 0.001f) continue

                    val inBuf = ByteBuffer.wrap(frame.pcm).order(ByteOrder.LITTLE_ENDIAN)
                    val samples = minOf(VoiceProtocol.FRAME_SAMPLES, frame.pcm.size / 2)
                    for (i in 0 until samples) {
                        val s = inBuf.short.toFloat() / 32768f
                        mixL[i] += s * gainL
                        mixR[i] += s * gainR
                    }
                    hasAny = true
                }

                if (hasAny) {
                    outBuf.clear()
                    for (i in 0 until VoiceProtocol.FRAME_SAMPLES) {
                        val l = (mixL[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                        val r = (mixR[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                        outBuf.putShort(l)
                        outBuf.putShort(r)
                    }
                    track.write(outBytes, 0, outBytes.size)
                }

                val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
                val sleepMs = frameMs - elapsedMs
                if (sleepMs > 0) Thread.sleep(sleepMs)
            }
        } catch (_: InterruptedException) {
            // нормальная остановка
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
        if (peer == null) return 0f to 0f
        val dx = peer.x - self.x
        val dy = peer.y - self.y
        val dz = peer.z - self.z
        val dist = sqrt(dx * dx + dy * dy + dz * dz)
        val effectiveMax = if (whisper) maxDist * 0.25 else maxDist
        if (dist >= effectiveMax) return 0f to 0f

        // Плавное затухание как в Simple Voice Chat
        val linear = (1.0 - dist / effectiveMax).coerceIn(0.0, 1.0)
        val attenuation = (linear * linear).toFloat()

        // Панорама L/R относительно угла поворота головы (Minecraft yaw)
        val yawRad = Math.toRadians(self.yaw)
        val rightX = -cos(yawRad)
        val rightZ = -sin(yawRad)
        val horiz = sqrt(dx * dx + dz * dz)
        val pan = if (horiz > 0.25) {
            ((dx * rightX + dz * rightZ) / horiz).coerceIn(-1.0, 1.0).toFloat()
        } else {
            0f
        }
        val gainL = attenuation * ((1f - pan) * 0.5f + 0.5f).coerceIn(0.25f, 1f)
        val gainR = attenuation * ((1f + pan) * 0.5f + 0.5f).coerceIn(0.25f, 1f)
        return gainL to gainR
    }

    private fun computeRms(pcm: ByteArray): Double {
        val buf = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
        val count = pcm.size / 2
        if (count == 0) return 0.0
        var sum = 0.0
        for (i in 0 until count) {
            val s = buf.short.toDouble()
            sum += s * s
        }
        return sqrt(sum / count)
    }

    companion object {
        private const val VAD_RMS_THRESHOLD = 420.0
        private const val VAD_HANGOVER_FRAMES = 10 // ~200 мс после конца речи
    }
}

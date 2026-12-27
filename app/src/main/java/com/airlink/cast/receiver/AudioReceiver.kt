package com.airlink.cast.receiver

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.util.Log
import com.airlink.cast.protocol.CastProtocol
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 超低延迟 UDP 音频接收器（48kHz Fast Track + 零积压追帧）：
 * 1. 使用 48kHz 原生采样率以命中 Android HAL Fast Track，消除重采样与 Normal Mixer 缓冲延迟
 * 2. 改用无重传阻断的 UDP (port + 1)，附带 [sessionId:4B][seq:4B] 头部防乱序与会话串扰
 * 3. 每次唤醒一次性排空网卡接收队列，仅保留最新 2 个分块（20ms），彻底杜绝 Wi-Fi 抖动或时钟漂移导致的声音越播越慢
 */
class AudioReceiver(private val audioPort: Int) {

    private val running = AtomicBoolean(false)
    @Volatile private var channelRef: DatagramChannel? = null
    @Volatile private var selectorRef: Selector? = null
    private var thread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        thread = Thread({ runLoop() }, "AirLink-AudioRx").apply { start() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { selectorRef?.wakeup() } catch (_: Exception) {}
        try { channelRef?.close() } catch (_: Exception) {}
        thread?.interrupt()
        thread = null
    }

    private fun runLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var audioTrack: AudioTrack? = null
        var selector: Selector? = null
        var channel: DatagramChannel? = null

        try {
            audioTrack = createLowLatencyTrack()
            channel = DatagramChannel.open().apply {
                configureBlocking(false)
                socket().reuseAddress = true
                socket().receiveBufferSize = 16 * 1024
                try { socket().trafficClass = 0x10 } catch (_: Exception) {}
                socket().bind(InetSocketAddress(audioPort))
            }
            channelRef = channel

            selector = Selector.open()
            selectorRef = selector
            channel.register(selector, SelectionKey.OP_READ)

            val recvBuf = ByteBuffer.allocate(
                CastProtocol.AUDIO_UDP_HEADER_BYTES + CastProtocol.AUDIO_CHUNK_BYTES + 256
            )
            val pendingQueue = ArrayDeque<ByteArray>(MAX_BUFFERED_PACKETS + 1)
            var currentSessionId = 0
            var hasSession = false
            var lastSeq = -1
            var isPlaying = false

            while (running.get()) {
                val ready = selector.select(IDLE_FLUSH_TIMEOUT_MS)
                if (!running.get()) break

                if (ready == 0) {
                    if (isPlaying) {
                        try {
                            audioTrack.pause()
                            audioTrack.flush()
                        } catch (_: Exception) {}
                        isPlaying = false
                        hasSession = false
                        lastSeq = -1
                    }
                    continue
                }

                selector.selectedKeys().clear()

                // 排空当前内核缓冲区内全部待读 UDP 包，只保留最新的 MAX_BUFFERED_PACKETS 个分块（20ms）
                while (running.get()) {
                    recvBuf.clear()
                    val remote = try {
                        channel.receive(recvBuf)
                    } catch (_: Exception) {
                        null
                    } ?: break

                    recvBuf.flip()
                    val totalLen = recvBuf.remaining()
                    if (totalLen <= CastProtocol.AUDIO_UDP_HEADER_BYTES) continue

                    val sessionId = recvBuf.int
                    val seq = recvBuf.int
                    val pcmLen = (totalLen - CastProtocol.AUDIO_UDP_HEADER_BYTES) and 1.inv()
                    if (pcmLen <= 0) continue

                    if (!hasSession || sessionId != currentSessionId) {
                        if (isPlaying) {
                            try {
                                audioTrack.pause()
                                audioTrack.flush()
                            } catch (_: Exception) {}
                            isPlaying = false
                        }
                        pendingQueue.clear()
                        currentSessionId = sessionId
                        hasSession = true
                        lastSeq = seq
                    } else {
                        val diff = seq - lastSeq
                        // 丢弃重复或迟到的乱序旧包
                        if (diff <= 0 && diff > -50) continue
                        lastSeq = seq
                    }

                    val pcm = ByteArray(pcmLen)
                    recvBuf.get(pcm, 0, pcmLen)
                    if (pendingQueue.size >= MAX_BUFFERED_PACKETS) {
                        pendingQueue.removeFirst()
                    }
                    pendingQueue.addLast(pcm)
                }

                if (pendingQueue.isNotEmpty()) {
                    if (!isPlaying) {
                        audioTrack.play()
                        isPlaying = true
                    }
                    while (pendingQueue.isNotEmpty() && running.get()) {
                        val chunk = pendingQueue.removeFirst()
                        audioTrack.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) Log.w(TAG, "AudioReceiver stopped: ${e.message}")
        } finally {
            try { audioTrack?.pause(); audioTrack?.flush(); audioTrack?.stop(); audioTrack?.release() } catch (_: Exception) {}
            try { selector?.close() } catch (_: Exception) {}
            try { channel?.close() } catch (_: Exception) {}
            selectorRef = null
            channelRef = null
        }
    }

    private fun createLowLatencyTrack(): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            CastProtocol.AUDIO_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(CastProtocol.AUDIO_CHUNK_BYTES * 2)

        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val format = AudioFormat.Builder()
            .setSampleRate(CastProtocol.AUDIO_SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build()

        return try {
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .build()
        } catch (e: Exception) {
            Log.w(TAG, "Low-latency AudioTrack fallback: ${e.message}")
            AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }
    }

    companion object {
        private const val TAG = "AudioReceiver"
        private const val MAX_BUFFERED_PACKETS = 2      // 最多保留 20ms 未播分块，超出直接追帧
        private const val IDLE_FLUSH_TIMEOUT_MS = 200L  // 超过 200ms 无音频包自动清空缓冲
    }
}

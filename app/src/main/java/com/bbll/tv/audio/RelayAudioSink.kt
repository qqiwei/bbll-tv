package com.bbll.tv.audio

import android.content.Context
import androidx.media3.common.AudioAttributes
import androidx.media3.common.AuxEffectInfo
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.exoplayer.audio.AudioSink
import java.nio.ByteBuffer

/**
 * 把 ExoPlayer 解码后的 PCM 直接推到局域网接收端，不再走电视扬声器。
 *
 * 关键点：`getCurrentPositionUs()` 返回“已经写出的媒体时间 − 整条音频链路延迟”。
 * ExoPlayer 以音频时钟为主时钟，视频会跟着这个位置走，于是画面被自动推迟了
 * 一个和耳机延迟等长的时间，音画对得上，不需要去改视频渲染器。
 *
 * 同时它也是唯一知道“写入到第几个采样”的地方，供 [AudioRelay] 用
 * “写入采样 − 接收端出声采样”反推延迟。
 */
class RelayAudioSink(private val context: Context) : AudioSink {

    private companion object {
        /** 允许比实时提前写入的量：太小会频繁欠载，太大只会增加延迟。 */
        const val LEAD_US = 100_000L
        const val MAX_DATAGRAM = 1150
    }

    @Volatile
    var writtenSamples: Long = 0L
        private set

    private var listener: AudioSink.Listener? = null
    private var audioAttributes: AudioAttributes = AudioAttributes.DEFAULT
    private var playbackParameters: PlaybackParameters = PlaybackParameters.DEFAULT
    private var volume: Float = 1f

    private var sampleRate = 48_000
    private var channels = 2
    private var bytesPerFrame = 4

    private var playing = false
    private var wallOriginUs = 0L
    private var frozenUs = 0L

    private var writeHeadMediaUs = C.TIME_UNSET
    private var lastReportedUs = C.TIME_UNSET
    private var ended = false

    private val scratch = ByteArray(64 * 1024)
    private var lastBufferLogAt = 0L

    init {
        AudioRelay.attachSink(this)
    }

    // ------------------------------------------------------------ 配置

    override fun setListener(listener: AudioSink.Listener) {
        this.listener = listener
    }

    override fun supportsFormat(format: Format): Boolean =
        formatSupport(format) == AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY

    override fun getFormatSupport(format: Format): Int = formatSupport(format)

    private fun formatSupport(format: Format): Int {
        // 注意：Media3 会用「编码格式的声道数/采样率」拼一个 PCM Format 来问
        // 能不能直通；有时这两个字段是 NO_VALUE，不能因此判定不支持，否则
        // 整条音轨会被标成 FORMAT_UNSUPPORTED（表现就是完全没有声音）。
        if (format.sampleMimeType != MimeTypes.AUDIO_RAW) return AudioSink.SINK_FORMAT_UNSUPPORTED
        val encoding = format.pcmEncoding
        if (encoding != C.ENCODING_PCM_16BIT && encoding != Format.NO_VALUE) {
            return AudioSink.SINK_FORMAT_UNSUPPORTED
        }
        return AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
    }

    override fun configure(format: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        val encoding = format.pcmEncoding
        if (encoding != C.ENCODING_PCM_16BIT && encoding != Format.NO_VALUE) {
            throw AudioSink.ConfigurationException("只支持 16bit PCM", format)
        }
        sampleRate = format.sampleRate.takeIf { it > 0 } ?: 48_000
        channels = format.channelCount.takeIf { it > 0 } ?: 2
        bytesPerFrame = 2 * channels
        android.util.Log.d(
            "BBLL-RELAY",
            "sink configure: ${format.sampleMimeType} ${sampleRate}Hz ${channels}ch pcm=${format.pcmEncoding}",
        )
        resetCounters()
        AudioRelay.newSession()
    }

    private fun resetCounters() {
        writtenSamples = 0
        writeHeadMediaUs = C.TIME_UNSET
        lastReportedUs = C.TIME_UNSET
        ended = false
        frozenUs = 0
        wallOriginUs = System.nanoTime() / 1000
    }

    // ------------------------------------------------------------ 时钟

    private fun virtualUs(): Long =
        if (playing) System.nanoTime() / 1000 - wallOriginUs else frozenUs

    override fun play() {
        if (playing) return
        wallOriginUs = System.nanoTime() / 1000 - frozenUs
        playing = true
        AudioRelay.resumePlayback()
    }

    override fun pause() {
        if (!playing) return
        frozenUs = System.nanoTime() / 1000 - wallOriginUs
        playing = false
        AudioRelay.pausePlayback()
    }

    override fun getCurrentPositionUs(sourceEnded: Boolean): Long {
        if (writeHeadMediaUs == C.TIME_UNSET) return AudioSink.CURRENT_POSITION_NOT_SET
        val latency = AudioRelay.totalLatencyUs(context)
        val computed = (writeHeadMediaUs - latency).coerceAtLeast(0)
        // 延迟变大时让时钟停住而不是回退，避免播放器把时钟回退当成异常
        if (lastReportedUs != C.TIME_UNSET && computed <= lastReportedUs) return lastReportedUs
        lastReportedUs = computed
        return computed
    }

    // ------------------------------------------------------------ 数据

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int,
    ): Boolean {
        val remaining = buffer.remaining()
        if (remaining < bytesPerFrame) {
            buffer.position(buffer.limit())
            return true
        }
        val frames = remaining / bytesPerFrame
        val length = frames * bytesPerFrame
        val writtenUs = writtenSamples * 1_000_000L / sampleRate
        if (writtenUs > virtualUs() + LEAD_US) {
            // 写得太超前：先不消费，等播放线程下一轮再来
            return false
        }

        val start = buffer.position()
        buffer.get(scratch, 0, length)
        buffer.position(buffer.limit())

        if (volume != 1f) applyGain(scratch, length)

        val first = writtenSamples
        var offset = 0
        while (offset < length) {
            val size = minOf(MAX_DATAGRAM, length - offset)
            AudioRelay.sendPcm(
                data = scratch,
                offset = offset,
                length = size,
                sampleRate = sampleRate,
                channels = channels,
                streamSample = first + offset / bytesPerFrame,
            )
            offset += size
        }

        writtenSamples += frames
        writeHeadMediaUs = presentationTimeUs + frames * 1_000_000L / sampleRate
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastBufferLogAt > 2_000) {
            lastBufferLogAt = nowMs
            android.util.Log.d(
                "BBLL-RELAY",
                "sink buffer: ${frames}f ${sampleRate}Hz ${channels}ch written=${writtenSamples} " +
                    "pace=${virtualUs() / 1000}ms",
            )
        }
        return true
    }

    /** 16bit 小端 PCM 的线性增益。 */
    private fun applyGain(data: ByteArray, length: Int) {
        var i = 0
        while (i + 1 < length) {
            val lo = data[i].toInt() and 0xff
            val hi = data[i + 1].toInt()
            val sample = ((hi shl 8) or lo)
            val scaled = (sample * volume).toInt().coerceIn(-32768, 32767)
            data[i] = (scaled and 0xff).toByte()
            data[i + 1] = ((scaled shr 8) and 0xff).toByte()
            i += 2
        }
    }

    override fun handleDiscontinuity() {
        // 时间戳跳变交给上层 flush/configure 处理
    }

    override fun playToEndOfStream() {
        ended = true
    }

    override fun isEnded(): Boolean = ended

    override fun hasPendingData(): Boolean = false

    override fun flush() {
        resetCounters()
        AudioRelay.newSession()
    }

    override fun reset() {
        resetCounters()
        AudioRelay.newSession()
    }

    override fun release() {
        if (playing) {
            frozenUs = System.nanoTime() / 1000 - wallOriginUs
            playing = false
        }
        AudioRelay.detachSink(this)
    }

    override fun setPlaybackParameters(playbackParameters: PlaybackParameters) {
        this.playbackParameters = playbackParameters
    }

    override fun getPlaybackParameters(): PlaybackParameters = playbackParameters

    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) = Unit
    override fun getSkipSilenceEnabled(): Boolean = false

    override fun setAudioAttributes(audioAttributes: AudioAttributes) {
        this.audioAttributes = audioAttributes
    }

    override fun getAudioAttributes(): AudioAttributes = audioAttributes

    override fun setAudioSessionId(audioSessionId: Int) = Unit
    override fun setAuxEffectInfo(auxEffectInfo: AuxEffectInfo) = Unit
    override fun getAudioTrackBufferSizeUs(): Long = 200_000

    override fun enableTunnelingV21() = Unit
    override fun disableTunneling() = Unit

    override fun setVolume(volume: Float) {
        this.volume = volume.coerceIn(0f, 1f)
    }
}

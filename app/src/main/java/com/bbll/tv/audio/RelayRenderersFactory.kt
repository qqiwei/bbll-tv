package com.bbll.tv.audio

import android.content.Context
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink

/**
 * 音频转发开启且接收端在线时，用 [RelayAudioSink] 替换默认扬声器输出；
 * 其余情况完全走原来的 DefaultAudioSink（电视出声）。
 */
class RelayRenderersFactory(context: Context) : DefaultRenderersFactory(context) {

    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink {
        android.util.Log.d("BBLL-RELAY", "buildAudioSink active=${AudioRelay.active}")
        if (AudioRelay.active) return RelayAudioSink(context.applicationContext)
        return super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams)!!
    }
}

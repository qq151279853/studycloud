package com.studycloud.tv.gate

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.view.KeyEvent

/**
 * 学习页出现时先发送媒体暂停并请求音频焦点；播放器继续输出时静音兜底。
 * 退出管控后恢复**原来的**静音状态——原先未静音的才恢复音量，
 * 否则会把家长自己调的静音给解除掉。
 */
class MediaController(private val context: Context) {

    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var focusRequest: AudioFocusRequest? = null
    private var mutedByUs = false
    private var volumeBeforeMute: Int? = null

    /** 上次是我们把播放按停的，答题结束回到视频应用后要替孩子把它按回去 */
    var pausedByUs = false
        private set

    fun pauseAndMute() {
        sendMediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
        pausedByUs = true
        requestFocus()

        if (mutedByUs) {
            return
        }

        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)

        // 原本就静音就不动它，退出时也不该擅自恢复音量
        if (current > 0) {
            volumeBeforeMute = current
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            mutedByUs = true
        }
    }

    fun restore() {
        abandonFocus()

        if (!mutedByUs) {
            return
        }

        volumeBeforeMute?.let { audio.setStreamVolume(AudioManager.STREAM_MUSIC, it, 0) }
        volumeBeforeMute = null
        mutedByUs = false
    }

    /**
     * 让刚才被我们按停的内容继续播。要等答题页真正退到后台、视频应用回到前台后再调，
     * 否则视频会在答题页底下先响起来。用 MEDIA_PLAY 而不是 PLAY_PAUSE：后者是开关，
     * 播放器若没理会我们的暂停键，再按一次反而把它停了。
     */
    fun resumeIfPausedByUs() {
        if (!pausedByUs) return
        pausedByUs = false
        sendMediaKey(KeyEvent.KEYCODE_MEDIA_PLAY)
    }

    private fun sendMediaKey(keyCode: Int) {
        runCatching {
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            audio.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
    }

    private fun requestFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build(),
                )
                .build()

            focusRequest = request
            audio.requestAudioFocus(request)
        } else {
            @Suppress("DEPRECATION")
            audio.requestAudioFocus(
                null,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            )
        }
    }

    private fun abandonFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { audio.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            audio.abandonAudioFocus(null)
        }
    }
}

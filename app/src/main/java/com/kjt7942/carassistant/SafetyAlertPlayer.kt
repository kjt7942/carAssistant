package com.kjt7942.carassistant

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/** 안내 전용 오프라인 음성. 덕킹은 발화 시간에만 유지한다. */
internal class SafetyAlertPlayer(context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener({ change -> if (change < 0) stop() }, main)
        .build()
    private var closed = false
    private var ready = false
    private var sequence = 0
    private var playing: String? = null
    private var endedAt = Long.MIN_VALUE / 2
    private var delivered: (() -> Unit)? = null
    private val timeout = Runnable { stop() }
    private val tts = TextToSpeech(context) { status -> main.post { initialize(status) } }

    private fun initialize(status: Int) {
        if (closed || status != TextToSpeech.SUCCESS) return
        runCatching {
            tts.setLanguage(Locale.KOREAN)
            val voices = tts.voices.orEmpty().filter {
                it.locale.language == Locale.KOREAN.language &&
                    !it.isNetworkConnectionRequired &&
                    TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
            }
            val voice = voices.firstOrNull { it == tts.voice } ?: voices.maxByOrNull { it.quality } ?: return
            if (tts.setVoice(voice) != TextToSpeech.SUCCESS) return
            tts.setAudioAttributes(attributes)
            tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String) {
                    main.post {
                        if (playing == utteranceId) {
                            delivered?.invoke()
                            delivered = null
                        }
                    }
                }

                override fun onDone(utteranceId: String) = finish(utteranceId)
                @Deprecated("TTS 구형 오류 콜백")
                override fun onError(utteranceId: String) = finish(utteranceId)
                override fun onError(utteranceId: String, errorCode: Int) = finish(utteranceId)
                override fun onStop(utteranceId: String, interrupted: Boolean) = finish(utteranceId)
            })
            ready = true
        }
    }

    private fun finish(id: String) {
        main.post { if (playing == id) releaseFocus() }
    }

    fun play(message: String, onStart: () -> Unit) {
        if (!ready || playing != null ||
            audio.mode == AudioManager.MODE_IN_CALL || audio.mode == AudioManager.MODE_IN_COMMUNICATION
        ) return
        if (runCatching { audio.requestAudioFocus(focus) }.getOrNull() != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return
        val id = "safety-${++sequence}"
        playing = id
        delivered = onStart
        main.postDelayed(timeout, 12_000)
        if (runCatching { tts.speak(message, TextToSpeech.QUEUE_FLUSH, null, id) }.getOrNull() != TextToSpeech.SUCCESS) {
            releaseFocus()
        }
    }

    /** 우리 안내의 끝소리를 다른 내비로 착각하지 않도록 끝난 뒤 2초까지 참이다. */
    fun recentlySpoke() = playing != null || SystemClock.elapsedRealtime() - endedAt < 2000

    private fun releaseFocus() {
        endedAt = SystemClock.elapsedRealtime()
        playing = null
        delivered = null
        main.removeCallbacks(timeout)
        runCatching { audio.abandonAudioFocusRequest(focus) }
    }

    fun stop() {
        if (playing == null) return
        runCatching { tts.stop() }
        releaseFocus()
    }

    fun close() {
        closed = true
        stop()
        tts.shutdown()
    }
}

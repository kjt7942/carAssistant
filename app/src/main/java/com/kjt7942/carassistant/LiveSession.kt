package com.kjt7942.carassistant

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.os.SystemClock
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.net.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

/** WebSocket 콜백을 막지 않고 마이크 입력과 답변 재생을 각각 처리한다. */
internal class LiveSession(
    val id: Int,
    private val event: (LiveSession, JSONObject) -> Unit
) : WebSocketListener() {
    companion object {
        private const val INPUT_RATE = 16000
        private const val OUTPUT_RATE = 24000
        private const val FRAME_BYTES = 3200
        private const val PCM = AudioFormat.ENCODING_PCM_16BIT
        // 답변 음성이 나가는 동안(과 직후)은 스피커 소리가 마이크로 다시 들어와 서버가 사용자의 끼어들기로 오인한다.
        // 이때는 마이크 입력을 무음으로 대체하고, 이 크기(RMS)보다 큰 소리로 말할 때만 끼어들 수 있게 한다.
        // 폰·차량 스피커에서 에코가 이 값을 넘으면 올리고, 끼어들기가 안 먹으면 내린다.
        private const val ECHO_TAIL_MS = 500L
        private const val BARGE_IN_RMS = 8000.0
        val attributes: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        private val client = OkHttpClient.Builder()
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .pingInterval(10, TimeUnit.SECONDS)
            .followRedirects(false)
            .build()
    }

    @Volatile private var closed = false
    @Volatile private var ready = false
    @Volatile private var speakingUntil = 0L
    @Volatile private var outputLevel = 0.0
    @Volatile var muted = false
    private var socket: WebSocket? = null
    private var startMessage: String? = null
    private var started = false
    private val micLock = Any()
    private var mic: AudioRecord? = null
    private val playbackLock = Any()
    private var track: AudioTrack? = null
    private var playbackGeneration = 0
    private var tail: Byte? = null
    private val playback = ThreadPoolExecutor(
        1, 1, 0, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>()  // Gemini는 실시간보다 빨리 보내므로 개수 제한 없이 쌓는다
    )

    @Synchronized
    fun connect(url: String, key: String, system: String) {
        startMessage = JSONObject().put("type", "start").put("key", key).put("system", system).toString()
        socket = client.newWebSocket(Request.Builder().url(url).build(), this)
    }

    @Synchronized
    override fun onOpen(webSocket: WebSocket, response: Response) {
        val message = startMessage
        startMessage = null
        if (!closed && message != null) {
            started = webSocket.send(message)
            if (!started) fail("연결 시작 요청을 보내지 못했습니다.")
        }
    }

    override fun onMessage(webSocket: WebSocket, text: String) {
        if (closed) return
        val message = try { JSONObject(text) } catch (_: Exception) {
            fail("라이브 서버의 응답 형식이 올바르지 않습니다.")
            return
        }
        when (message.optString("type")) {
            "ready" -> if (!ready) {
                ready = true
                event(this, message)
                Thread { record(webSocket) }.start()
            }
            "interrupted" -> {
                flushPlayback()
                event(this, message)
            }
            "error", "end" -> event(this, message)
            "in_text", "out_text", "turn_complete", "tool" -> if (ready) event(this, message)
        }
    }

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
        if (!ready || closed || bytes.size == 0) return
        synchronized(playbackLock) {
            val generation = playbackGeneration
            // 24 kHz 16비트 모노: 48바이트가 1ms. 서버가 실시간보다 빨리 보내므로 끝나는 시각을 이어서 늘린다.
            speakingUntil = maxOf(SystemClock.elapsedRealtime(), speakingUntil) + bytes.size / 48
            try {
                playback.execute { play(bytes, generation) }
            } catch (_: RejectedExecutionException) {
                if (!closed) fail("답변 음성 재생이 늦어 라이브 연결을 종료합니다.")
            }
        }
    }

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(1000, null)
        if (!closed) fail("라이브 서버 연결이 닫혔습니다.")
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
        if (!closed) fail(when (response?.code) {
            401, 403 -> "라이브 서버가 헤르메스 키를 거부했습니다."
            else -> if (ready) "라이브 서버 연결이 끊겼습니다." else "라이브 서버에 연결하지 못했습니다."
        })
    }

    fun toolResult(toolId: String, result: String) {
        if (ready && !closed && socket?.send(
                JSONObject().put("type", "tool_result").put("id", toolId).put("result", result).toString()
            ) != true) fail("명령 실행 결과를 서버에 보내지 못했습니다.")
    }

    @Synchronized
    fun close(sendStop: Boolean) {
        closed = true
        startMessage = null
        synchronized(micLock) { runCatching { mic?.stop() } }
        flushPlayback()
        playback.shutdownNow()
        synchronized(playbackLock) {
            runCatching { track?.release() }
            track = null
        }
        socket?.let {
            if (started && sendStop) it.send("{\"type\":\"stop\"}")
            if (started) it.close(1000, null) else it.cancel()
        }
        socket = null
    }

    private fun fail(reason: String) {
        if (!closed) event(this, JSONObject().put("type", "error").put("msg", reason))
    }

    @SuppressLint("MissingPermission")
    private fun record(webSocket: WebSocket) {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val min = AudioRecord.getMinBufferSize(INPUT_RATE, channel, PCM)
        var input: AudioRecord? = null
        var aec: AcousticEchoCanceler? = null
        var ns: NoiseSuppressor? = null
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            check(min > 0)
            val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, INPUT_RATE,
                channel, PCM, maxOf(min, FRAME_BYTES * 2))
            input = recorder
            check(recorder.state == AudioRecord.STATE_INITIALIZED)
            aec = runCatching { AcousticEchoCanceler.create(recorder.audioSessionId) }.getOrNull()
            ns = runCatching { NoiseSuppressor.create(recorder.audioSessionId) }.getOrNull()
            runCatching { aec?.setEnabled(true) }
            runCatching { ns?.setEnabled(true) }
            synchronized(micLock) {
                if (closed) return
                mic = recorder
                recorder.startRecording()
                check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            }
            val samples = ShortArray(FRAME_BYTES / 2)
            val pcm = ByteBuffer.allocate(FRAME_BYTES).order(ByteOrder.LITTLE_ENDIAN)
            var used = 0
            while (!closed) {
                val count = recorder.read(samples, used, samples.size - used)
                if (closed) break
                check(count > 0)
                used += count
                if (used == samples.size) {
                    if (muted) samples.fill(0)
                    // 화면의 음량 표시(초당 10번): 답변 중에는 답변 소리, 아니면 마이크 소리의 크기
                    val speaking = SystemClock.elapsedRealtime() < speakingUntil
                    val loudness = if (speaking) outputLevel else rms(samples)
                    event(this, JSONObject().put("type", "level").put("speaking", speaking)
                        .put("v", sqrt(loudness / 8000).coerceAtMost(1.0)))
                    if (SystemClock.elapsedRealtime() < speakingUntil + ECHO_TAIL_MS) {
                        val level = rms(samples)
                        if (level < BARGE_IN_RMS) samples.fill(0)
                        Log.d("LiveGate", "답변 중 마이크 RMS=${level.toInt()}")
                    }
                    pcm.asShortBuffer().put(samples)
                    if (webSocket.queueSize() >= FRAME_BYTES * 10L || !webSocket.send(pcm.array().toByteString())) {
                        fail("마이크 음성을 서버에 보내지 못했습니다.")
                        break
                    }
                    used = 0
                }
            }
        } catch (_: Exception) {
            fail("라이브 모드에서 마이크를 사용할 수 없습니다.")
        } finally {
            synchronized(micLock) {
                mic = null
                runCatching { input?.stop() }
                runCatching { aec?.release() }
                runCatching { ns?.release() }
                runCatching { input?.release() }
            }
        }
    }

    private fun rms(pcm: ByteArray, size: Int): Double {
        val samples = ShortArray(size / 2)
        ByteBuffer.wrap(pcm, 0, size).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples)
        return if (samples.isEmpty()) 0.0 else rms(samples)
    }

    private fun rms(samples: ShortArray): Double {
        var sum = 0.0
        for (s in samples) sum += s.toDouble() * s
        return sqrt(sum / samples.size)
    }

    private fun flushPlayback() {
        synchronized(playbackLock) {
            playbackGeneration++
            speakingUntil = 0
            playback.queue.clear()
            tail = null
            runCatching { track?.pause() }
            runCatching { track?.flush() }
        }
    }

    private fun play(bytes: ByteString, generation: Int) {
        try {
            val frame = synchronized(playbackLock) {
                if (closed || generation != playbackGeneration) return
                val data = bytes.toByteArray()
                val joined = tail?.let { byteArrayOf(it) + data } ?: data
                tail = if (joined.size % 2 != 0) joined.last() else null
                joined
            }
            val size = frame.size and -2
            outputLevel = rms(frame, size)
            var offset = 0
            while (offset < size) {
                val count = synchronized(playbackLock) {
                    if (closed || generation != playbackGeneration) return
                    val output = track ?: createTrack().also { track = it }
                    if (output.playState != AudioTrack.PLAYSTATE_PLAYING) output.play()
                    output.write(frame, offset, size - offset, AudioTrack.WRITE_NON_BLOCKING)
                }
                check(count >= 0)
                if (count == 0) Thread.sleep(5) else offset += count
            }
        } catch (_: InterruptedException) {
        } catch (_: Exception) {
            fail("라이브 답변 음성을 재생하지 못했습니다.")
        }
    }

    private fun createTrack(): AudioTrack {
        val channel = AudioFormat.CHANNEL_OUT_MONO
        val min = AudioTrack.getMinBufferSize(OUTPUT_RATE, channel, PCM)
        check(min > 0)
        return AudioTrack.Builder()
            .setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder().setEncoding(PCM)
                .setSampleRate(OUTPUT_RATE).setChannelMask(channel).build())
            .setBufferSizeInBytes(min)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }
}

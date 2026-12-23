package com.kjt7942.carassistant

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.IBinder
import android.os.SystemClock
import android.util.Log

/** 다른 앱(라디오·내비) 뒤에서도 차량 비서와 안전운전(카카오 SDK의 방지턱·단속카메라 안내)을 유지한다. */
class KeepAliveService : Service() {
    private var tracking = false
    private var player: SafetyAlertPlayer? = null
    private var guide: SafetyGuideBridge? = null
    private val tracker = SafetyTracker()
    private var naviUntil = 0L

    override fun onCreate() {
        super.onCreate()
        current = this
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(CHANNEL_ID, "백그라운드 실행", NotificationManager.IMPORTANCE_LOW)
            ch.setShowBadge(false)
            ch.setSound(null, null)
            nm.createNotificationChannel(ch)
        }
        showForeground(location = false)
    }

    private fun showForeground(location: Boolean) {
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("차량 비서")
            .setContentText(if (location) "안전운전 알림 및 문자·전화 알림 사용 중" else "문자·전화 알림과 루틴을 기다리는 중")
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        // Android 10~13에서도 위치를 쓸 때는 location 유형을 명시한다.
        val base = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        val type = if (location) base or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else base
        startForeground(NOTIF_ID, n, type)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_REFRESH_SAFETY) refreshSafety()
        return START_STICKY
    }

    private fun refreshSafety() {
        if (!safetyEnabled(this) || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            if (tracking) {
                stopTracking()
                showForeground(location = false)
            }
            return
        }
        if (tracking) return

        try {
            showForeground(location = true)
        } catch (e: RuntimeException) {
            Log.w("KeepAliveService", "안전운전 서비스를 시작하지 못했습니다.", e)
            showForeground(location = false)
            return
        }
        tracking = true
        player = SafetyAlertPlayer(applicationContext)
        guide = (guide ?: SafetyGuideBridge(application, ::onSafety)).also { it.start() }
    }

    private fun onSafety(items: List<SafetyItem>, triggered: SafetyItem?, speedKmh: Int) {
        if (!tracking) return
        val now = SystemClock.elapsedRealtime()
        triggered?.let { tracker.trigger(it, now) }
        val ahead = tracker.ahead(items + listOfNotNull(triggered?.takeIf { t -> items.none { it.id == t.id } }), speedKmh, now)
        if (naviSpeaking()) naviUntil = now + NAVI_QUIET_MS
        if (!appInFront) return // 뒤에 있을 때는 지점만 기억해 두고 알리지 않는다
        ahead.firstOrNull()?.let { safetyDisplay?.invoke(it, speedKmh) }
        if (now < naviUntil || voiceBlocked?.invoke() == true) return
        val notice = tracker.next(ahead, speedKmh) ?: return
        player?.play(notice.message()) {
            Log.i("SafetyGuide", "읽음 ${notice.item.meters}m ${speedKmh}km/h: ${notice.message()}")
            tracker.delivered(notice)
        }
    }

    /**
     * 다른 앱이 길안내용 소리를 내는 중인지 본다(권한 불필요).
     * ponytail: 안내를 일반 미디어 소리로 내는 내비는 알아채지 못한다. 그런 앱이 확인되면 사용 정보 접근 권한으로 앞 화면 앱을 본다.
     */
    private fun naviSpeaking(): Boolean = player?.recentlySpoke() != true &&
        getSystemService(AudioManager::class.java).activePlaybackConfigurations.any {
            it.audioAttributes.usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
        }

    private fun stopTracking() {
        tracking = false
        guide?.stop()
        player?.close()
        player = null
    }

    override fun onDestroy() {
        if (current === this) current = null
        stopTracking()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "keepalive"
        const val NOTIF_ID = 1001
        internal const val ACTION_REFRESH_SAFETY = "com.kjt7942.carassistant.REFRESH_SAFETY"
        private var current: KeepAliveService? = null
        internal var appInFront = false
        /** 참이면 음성 없이 화면으로만 알린다(비서 음성·라이브 대화·통화·라디오). */
        internal var voiceBlocked: (() -> Boolean)? = null
        internal var safetyDisplay: ((SafetyItem, Int) -> Unit)? = null
        private const val NAVI_QUIET_MS = 5 * 60_000L // 내비 안내가 들린 뒤 우리 음성을 쉬는 시간

        internal fun setBackground(value: Boolean) {
            current?.guide?.setBackground(value)
        }

        internal fun safetyEnabled(context: Context): Boolean =
            context.getSharedPreferences("safety", Context.MODE_PRIVATE).getBoolean("cameraAlerts", false)

        internal fun saveSafetyEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences("safety", Context.MODE_PRIVATE).edit().putBoolean("cameraAlerts", enabled).apply()
            if (!enabled) current?.refreshSafety()
        }

        internal fun stopSafetySpeech() {
            current?.player?.stop()
        }
    }
}

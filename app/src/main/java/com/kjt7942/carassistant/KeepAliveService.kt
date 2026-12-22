package com.kjt7942.carassistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors
import java.util.zip.GZIPInputStream

/** 다른 앱(라디오·내비) 뒤에서도 차량 비서와 안전운전 GPS를 유지한다. */
class KeepAliveService : Service() {
    private lateinit var locations: LocationManager
    private val main = Handler(Looper.getMainLooper())
    private val loader = Executors.newSingleThreadExecutor()
    private var points: List<SafetyPoint> = emptyList()
    private var loading = false
    private var destroyed = false
    private var tracking = false
    private var player: SafetyAlertPlayer? = null
    private val announced = mutableSetOf<Int>()
    private val warned = mutableSetOf<Int>()
    private val listener = object : LocationListener {
        override fun onLocationChanged(location: Location) = considerAlert(location)
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
        @Deprecated("Android 10 위치 리스너 호환용")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
    }

    override fun onCreate() {
        super.onCreate()
        current = this
        locations = getSystemService(LocationManager::class.java)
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

    @SuppressLint("MissingPermission")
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
            locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, listener, Looper.getMainLooper())
            tracking = true
        } catch (e: RuntimeException) {
            Log.w("KeepAliveService", "안전운전 GPS를 시작하지 못했습니다.", e)
            showForeground(location = false)
            return
        }
        player = SafetyAlertPlayer(applicationContext)
        if (points.isEmpty() && !loading) {
            loading = true
            loader.execute {
                val loaded = runCatching {
                    GZIPInputStream(assets.open("safety-cameras.csv.gzip")).bufferedReader().useLines { lines ->
                        lines.mapIndexed { index, row ->
                            val (lat, lon, limit) = row.split(',')
                            SafetyPoint(index, lat.toInt() / 100_000.0, lon.toInt() / 100_000.0, limit.toInt())
                        }.toList()
                    }
                }.onFailure { Log.w("KeepAliveService", "단속카메라 파일을 읽지 못했습니다.", it) }
                main.post {
                    if (destroyed) return@post
                    points = loaded.getOrDefault(emptyList())
                    loading = false
                }
            }
        }
    }

    private fun considerAlert(location: Location) {
        if (!tracking || points.isEmpty()) return
        val age = SystemClock.elapsedRealtimeNanos() - location.elapsedRealtimeNanos
        if (age !in 0L..4_000_000_000L || !location.hasAccuracy() || location.accuracy > 30 ||
            !location.hasSpeed() || !location.hasBearing() ||
            (location.hasBearingAccuracy() && location.bearingAccuracyDegrees > 30)
        ) return
        val fix = DrivingFix(location.latitude, location.longitude, location.bearing.toDouble(), location.speed.toDouble())
        val alert = nextSafetyAlert(fix, points, announced, warned) ?: return
        if (assistantAudioBusy?.invoke() == true) return
        player?.play(alert.message()) {
            if (alert.introduction) announced.add(alert.point.id)
            if (alert.speeding) warned.add(alert.point.id)
        }
    }

    private fun stopTracking() {
        tracking = false
        locations.removeUpdates(listener)
        player?.close()
        player = null
    }

    override fun onDestroy() {
        destroyed = true
        if (current === this) current = null
        stopTracking()
        loader.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "keepalive"
        const val NOTIF_ID = 1001
        internal const val ACTION_REFRESH_SAFETY = "com.kjt7942.carassistant.REFRESH_SAFETY"
        private var current: KeepAliveService? = null
        internal var assistantAudioBusy: (() -> Boolean)? = null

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

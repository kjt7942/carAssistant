package com.kjt7942.carassistant

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.location.Location
import android.bluetooth.BluetoothAdapter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.view.InputDevice
import android.view.KeyEvent
import android.media.ToneGenerator
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.view.View
import android.view.WindowManager
import android.view.ViewGroup
import android.widget.Toast
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * 차량 비서: WebView(화면) + 네이티브 기능(GPS, 음성 인식, 음성 출력, 자동 업데이트)을 연결하는 단일 화면 앱.
 * 화면은 assets/index.html(또는 내려받은 최신 화면), 네이티브 기능은 Android 객체(Bridge)로 호출한다.
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    @Volatile private var destroyed = false
    private val main = Handler(Looper.getMainLooper())
    private val ioExec = Executors.newSingleThreadExecutor()
    private val aiExec = Executors.newSingleThreadExecutor()
    private var keyProbe = false
    @Volatile private var dialPending = false
    private var mediaSession: MediaSession? = null

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsKo = -99
    private var ttsGen = 0

    private var recognizer: SpeechRecognizer? = null

    private var locMgr: LocationManager? = null
    private var locListener: LocationListener? = null
    private var lastLoc: Location? = null
    private var lastLocAt = 0L

    // ---- 업데이트 상태 ----
    private val versionUrl = "https://github.com/kjt7942/carAssistant/releases/download/latest/version.json"
    private val actionInstall = "com.kjt7942.carassistant.INSTALL_STATUS"
    private var uiLoadId = 0
    private var uiOkFlag = false
    private var curUi = 0
    private var uiSource = "내장"
    private var updState = "대기"
    private var lastCheckAt = 0L
    private var apkFile: File? = null

    // 통신을 거의 쓰지 않도록, 자동 확인은 시동을 걸 때 한 번만 한다(주기적 확인 없음).
    // 실패했을 때만 2분·10분·60분 뒤 다시 해 보고, 통신이 다시 붙는 순간에도 한 번 해 본다.
    // 기기가 꺼지지 않고 절전했다가 깨어나는 경우도 시동으로 본다: 절전한 시간이 늘었는지로 구분한다.
    private var checkedSleep = -1L
    private fun sleepGap(): Long = android.os.SystemClock.elapsedRealtime() - android.os.SystemClock.uptimeMillis()
    private var schedulerOn = false
    private var checking = false
    private var checkFails = 0
    private var checkPending = false
    private var vpnNoticeShown = false
    private var autoPromptedVer = 0
    private var installWaitVer = 0
    private var stillCount = 0
    private var netCallback: ConnectivityManager.NetworkCallback? = null

    private val checkRunnable = Runnable { autoCheck() }

    private fun updPrefs() = getSharedPreferences("upd", MODE_PRIVATE)

    /** 자동 확인: 이번 시동에서 이미 확인했으면 통신하지 않는다. */
    private fun autoCheck() {
        if (destroyed) return
        schedulerOn = true
        main.removeCallbacks(checkRunnable)
        if (checkedSleep >= 0 && sleepGap() - checkedSleep < 60_000) {
            offerPendingApk()
            return
        }
        checkUpdates(false)
    }

    private fun afterCheck(ok: Boolean) {
        checking = false
        if (destroyed) return
        main.removeCallbacks(checkRunnable)
        if (ok) {
            checkFails = 0
            checkPending = false
            checkedSleep = sleepGap()
            updPrefs().edit().putLong("lastOkAt", System.currentTimeMillis()).apply()
        } else {
            checkFails += 1
            checkPending = true
            val wait = when (checkFails) {
                1 -> 2L
                2 -> 10L
                else -> 60L
            }
            main.postDelayed(checkRunnable, wait * 60 * 1000)
        }
    }

    // ---------- 폰 연결: 같은 와이파이(핫스팟)에 있는 폰 브라우저에서 연동 정보를 보내 준다 ----------
    private var pairSock: java.net.ServerSocket? = null

    private fun pairStop() {
        try {
            pairSock?.close()
        } catch (e: Exception) {
        }
        pairSock = null
    }

    private fun isPrivateIpv4(h: String): Boolean {
        val p = h.split(".")
        if (p.size != 4) return false
        val a = p[0].toIntOrNull() ?: return false
        val b = p[1].toIntOrNull() ?: return false
        return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
    }

    private fun localIps(): String {
        val all = ArrayList<Pair<String, String>>()
        try {
            val en = java.net.NetworkInterface.getNetworkInterfaces()
            while (en.hasMoreElements()) {
                val ni = en.nextElement()
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.lowercase(Locale.ROOT)
                // VPN(tun)·셀룰러(rmnet/ccmni)·가상 인터페이스는 폰 연결 주소로 쓰지 않는다
                if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("rmnet") ||
                    name.startsWith("ccmni") || name.startsWith("dummy") || name.startsWith("sit") ||
                    name.startsWith("ip6tnl")
                ) continue
                val ad = ni.inetAddresses
                while (ad.hasMoreElements()) {
                    val a = ad.nextElement()
                    if (a is java.net.Inet4Address && !a.isLoopbackAddress) {
                        val host = a.hostAddress ?: continue
                        all.add(Pair(name, host))
                    }
                }
            }
        } catch (e: Exception) {
        }
        // 핫스팟·Wi-Fi·유선 인터페이스를 우선하고, 없을 때만 사설망 주소를 쓴다
        val preferred = all.filter { (n, _) ->
            n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan") ||
                n.startsWith("softap") || n.startsWith("eth")
        }
        val chosen = if (preferred.isNotEmpty()) preferred else all.filter { (_, h) -> isPrivateIpv4(h) }
        return chosen.map { it.second }.distinct().joinToString(",")
    }

    private val pairPage = """<!doctype html><html lang="ko"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><title>차량 비서 연결</title>
<body style="font-family:sans-serif;background:#05070a;color:#e6eef2;padding:24px;line-height:1.6">
<h2>차량 비서 연결</h2><p id="m">연동 정보를 차로 보냅니다.</p>
<form id="f" method="post"><p>토큰<br><input name="t" id="t" style="width:100%;font-size:16px;padding:10px" autocomplete="off"></p>
<p>저장소 (계정/이름)<br><input name="r" id="r" style="width:100%;font-size:16px;padding:10px" autocomplete="off"></p>
<p><button style="font-size:18px;padding:12px 24px">차로 보내기</button></p></form>
<script>var h=new URLSearchParams(location.hash.slice(1));if(h.get('t')){document.getElementById('t').value=h.get('t');document.getElementById('r').value=h.get('r')||'';history.replaceState(null,'',location.pathname);document.getElementById('f').submit()}</script>
</body></html>"""

    private fun pairReply(o: java.io.OutputStream, body: String) {
        val b = body.toByteArray(Charsets.UTF_8)
        o.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${b.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
        o.write(b)
        o.flush()
    }

    private fun pairHandle(sock: java.net.Socket, code: String): Boolean {
        sock.soTimeout = 8000
        val inp = java.io.BufferedInputStream(sock.getInputStream())
        val out = sock.getOutputStream()
        val head = java.io.ByteArrayOutputStream()
        var st = 0
        while (st < 4 && head.size() < 16384) {
            val c = inp.read()
            if (c < 0) break
            head.write(c)
            st = if ((st % 2 == 0 && c == 13) || (st % 2 == 1 && c == 10)) st + 1 else if (c == 13) 1 else 0
        }
        val lines = String(head.toByteArray(), Charsets.ISO_8859_1).split("\r\n")
        val first = lines.firstOrNull()?.split(" ") ?: return false
        if (first.size < 2) return false
        val path = first[1].substringBefore('?')
        if (path.trim('/') != code) {
            pairReply(out, "<meta charset=utf-8><body style='font-family:sans-serif;padding:24px'>주소 끝의 숫자가 맞지 않습니다. 차 화면에 나온 주소를 다시 확인해 주세요.")
            return false
        }
        if (first[0] != "POST") {
            pairReply(out, pairPage)
            return false
        }
        var len = 0
        for (l in lines) if (l.startsWith("content-length:", true)) len = l.substring(15).trim().toIntOrNull() ?: 0
        if (len <= 0 || len > 8192) return false
        val buf = ByteArray(len)
        var got = 0
        while (got < len) {
            val n = inp.read(buf, got, len - got)
            if (n < 0) break
            got += n
        }
        var tok = ""
        var repo = ""
        for (kv in String(buf, 0, got, Charsets.UTF_8).split("&")) {
            val k = kv.substringBefore('=')
            val v = java.net.URLDecoder.decode(kv.substringAfter('=', ""), "UTF-8").trim()
            if (k == "t") tok = v else if (k == "r") repo = v
        }
        if (tok.length < 20) {
            pairReply(out, "<meta charset=utf-8><body style='font-family:sans-serif;padding:24px'>토큰이 비어 있거나 너무 짧습니다. 뒤로 가서 다시 입력해 주세요.")
            return false
        }
        js("onPairToken", JSONObject().put("token", tok).put("repo", repo))
        pairReply(out, "<meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'><body style='font-family:sans-serif;background:#05070a;color:#e6eef2;padding:24px'><h2>차에 연결했습니다</h2>이 창은 닫아도 됩니다.")
        return true
    }

    /** 10분 동안만 열어 둔다. 주소 끝의 숫자(code)를 아는 기기만 보낼 수 있다. 돌려주는 값: 이 기기의 주소 목록 */
    private fun pairStart(code: String): String {
        pairStop()
        val ss = try {
            java.net.ServerSocket().apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress(8765))
            }
        } catch (e: Exception) {
            return ""
        }
        pairSock = ss
        Thread {
            val end = System.currentTimeMillis() + 10 * 60 * 1000
            try {
                ss.soTimeout = 15000
                while (!ss.isClosed && System.currentTimeMillis() < end) {
                    val sock = try {
                        ss.accept()
                    } catch (e: java.net.SocketTimeoutException) {
                        continue
                    }
                    var done = false
                    try {
                        done = pairHandle(sock, code)
                    } catch (e: Exception) {
                    } finally {
                        try {
                            sock.close()
                        } catch (e: Exception) {
                        }
                    }
                    if (done) break
                }
            } catch (e: Exception) {
            }
            try {
                ss.close()
            } catch (e: Exception) {
            }
            if (pairSock === ss) pairSock = null
        }.start()
        return localIps()
    }

    private fun watchNetwork() {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    main.postDelayed({
                        // 통신이 막 붙었다: 아까 실패한 확인이 있으면 지금 다시 한다.
                        if (checkPending && !checking && System.currentTimeMillis() - lastCheckAt > 20_000) autoCheck()
                        js("onNativeNet", JSONObject().put("on", true))
                    }, 3000)
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            netCallback = cb
        } catch (e: Exception) {
        }
    }

    private fun apkDest(): File = File(File(cacheDir, "update"), "carAssistant.apk")

    /** 이미 받아 둔 새 버전 파일이 있으면 다시 받지 않고 설치만 이어서 한다. 지난 파일은 지운다. */
    private fun offerPendingApk() {
        val pr = updPrefs()
        val v = pr.getInt("apkVer", 0)
        val f = apkDest()
        if (v <= installedVersionCode()) {
            if (f.exists()) f.delete()
            if (v != 0) pr.edit().remove("apkVer").apply()
            return
        }
        if (!f.exists()) return
        apkFile = f
        updState = "설치 대기 (v$v)"
        if (autoPromptedVer != v) upd("ready", "", v)
        tryAutoInstall(v)
    }

    private val reqCode = 7
    private val perms: Array<String> = if (Build.VERSION.SDK_INT >= 31) {
        arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.BLUETOOTH_CONNECT
        )
    } else {
        arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.RECORD_AUDIO
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        KeepAliveService.voiceBlocked = safetyVoiceBlocked
        KeepAliveService.safetyDisplay = safetyDisplay

        web = WebView(this)
        setContentView(web)
        try {
            startForegroundService(Intent(this, KeepAliveService::class.java))
        } catch (e: Exception) {
        }
        web.setBackgroundColor(0xFF05070A.toInt())
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        // 기기의 '글자 크기' 설정이 화면에 덧붙지 않게 (차 기기는 글자 크기가 크게 설정되어 있어 글자가 줄바뀜되었다)
        web.settings.textZoom = 100
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webViewClient = object : WebViewClient() {
            // 화면 엔진이 죽으면(메모리 부족 등) 앱이 같이 죽지 않도록 화면을 새로 만든다.
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                main.post { recreate() }
                return true
            }
        }
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Bridge(), "Android")
        loadUi()

        // 앱이 설치·삭제되면 앱 목록을 다시 만든다
        try {
            val pf = IntentFilter().apply { addAction(Intent.ACTION_PACKAGE_ADDED); addAction(Intent.ACTION_PACKAGE_REMOVED); addAction(Intent.ACTION_PACKAGE_REPLACED); addDataScheme("package") }
            registerReceiver(pkgReceiver, pf)
        } catch (e: Exception) {
        }
        val filter = IntentFilter(actionInstall)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(installReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(installReceiver, filter)
        }

        abandonFocus() // 앱이 볼륨을 낮춘 채로 종료됐다면 원래 볼륨으로 복구
        initTts()
        if (!hasAll()) requestPermissions(perms, reqCode)
        watchNetwork()
        main.postDelayed(checkRunnable, 8000)
        main.postDelayed({ announceUpdated() }, 6000)
        main.postDelayed({ emitIntent(intent) }, 1800)
        // 시동 직후 바쁜 시간이 지나면 앱 목록을 미리 만들어 둔다
        main.postDelayed({ Thread { try { appsList(true) } catch (e: Throwable) {} }.start() }, 20000)
    }

    private fun fullscreenOn(): Boolean = getSharedPreferences("ui", MODE_PRIVATE).getBoolean("full", true)

    /** 상태줄·내비게이션 막대를 숨기고 화면 전체를 쓴다. */
    @Suppress("DEPRECATION")
    private fun applyFullscreen() {
        val dv = window.decorView
        if (fullscreenOn()) {
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            dv.systemUiVisibility = (View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
            dv.setOnSystemUiVisibilityChangeListener { v ->
                if (fullscreenOn() && (v and View.SYSTEM_UI_FLAG_FULLSCREEN) == 0) {
                    main.postDelayed({ applyFullscreen() }, 1500)
                }
            }
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            dv.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            dv.setOnSystemUiVisibilityChangeListener(null)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyFullscreen()
    }

    private var inFront = false
    private var recognitionBusy = false
    private val safetyVoiceBlocked: () -> Boolean = {
        recognitionBusy || liveSession != null || speakFocusHeld ||
            k100Track != null || tts?.isSpeaking == true || inCall() || soundSource == 1 // 1 = 라디오
    }

    private val safetyDisplay: (SafetyItem, Int) -> Unit = { item, speed ->
        js("onSafetyNotice", JSONObject()
            .put("title", safetyTitle(item.code, item.limitKmh))
            .put("meters", item.meters)
            .put("speeding", item.speeding(speed)))
    }

    private fun refreshSafetyService() {
        if (!inFront || !KeepAliveService.safetyEnabled(this) ||
            !granted(Manifest.permission.ACCESS_FINE_LOCATION)
        ) return
        runCatching {
            startForegroundService(Intent(this, KeepAliveService::class.java)
                .setAction(KeepAliveService.ACTION_REFRESH_SAFETY))
        }
    }

    private fun pushSafetySetting() {
        js("onSafetyAlerts", JSONObject()
            .put("enabled", KeepAliveService.safetyEnabled(this))
            .put("hasPermission", granted(Manifest.permission.ACCESS_FINE_LOCATION)))
    }
    private var backAt = 0L

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // 다른 앱(MP3 등) 위에서 호출됐는지 기억해 두었다가, 끝나면 그 앱으로 돌려보낸다.
        if (!inFront) backAt = System.currentTimeMillis()
        setIntent(intent)
        emitIntent(intent)
    }

    /** 음성 비서 호출 신호(핸들 음성 버튼 등)로 열렸는지 화면에 알린다. */
    private fun emitIntent(i: Intent?) {
        val a = i?.action ?: return
        if (a == Intent.ACTION_MAIN) return
        js("onNativeIntent", JSONObject().put("action", a).put("cats", (i.categories ?: emptySet<String>()).joinToString(",")).put("type", i.type ?: "").put("from", i.`package` ?: ""))
    }

    override fun onResume() {
        Thread { ensureVpn(0) }.start()
        if (!btHubOk) btHubKeepTrying()
        super.onResume()
        inFront = true
        KeepAliveService.appInFront = true
        watchSoundSource()
        try { web.onResume() } catch (e: Exception) {}
        applyFullscreen()
        startLocation()
        refreshSafetyService()
        pushSafetySetting()
        // 절전에서 깨어났으면(다시 시동) 한 번 확인한다. 같은 시동 안에서는 다시 확인하지 않는다.
        if (schedulerOn && !checking) autoCheck()
    }

    override fun onStart() {
        super.onStart()
        KeepAliveService.setBackground(false)
        js("onNativeVisible", JSONObject().put("on", true))
    }

    override fun onStop() {
        KeepAliveService.setBackground(true)
        js("onNativeVisible", JSONObject().put("on", false))
        super.onStop()
    }

    /** 뒤로 버튼: 열린 화면을 하나 닫고, 첫 화면이면 앱을 끄지 않고 뒤로 보낸다. */
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        js("onEndKey", JSONObject())
    }

    override fun onPause() {
        inFront = false
        KeepAliveService.appInFront = false
        KeepAliveService.stopSafetySpeech()
        stopLive()
        setKeyProbe(false)
        // 화면을 벗어나면 마이크를 닫는다. 돌아와서 다시 누르면 startListening(true)가 새 세션으로 시작한다.
        sttGen++
        sttRetry = 0
        sttCancelled = true
        sttIgnoreUntil = System.currentTimeMillis() + 2500
        try { recognizer?.cancel() } catch (e: Exception) {}
        abandonFocus()
        stopLocation()
        // 화면 그리기·애니메이션만 쉰다 (자바스크립트는 계속 돌아 전화·문자 알림과 루틴은 그대로 동작)
        try { web.onPause() } catch (e: Exception) {}
        super.onPause()
    }

    // 스마트폰(작은 화면)에서는 앱을 끝낼 때 Tailscale VPN을 끊는다 (결제 앱 등이 VPN 때문에 안 되는 문제). 차(헤드유닛)는 그대로 둔다.
    private fun tsOffOnExit(): Boolean =
        getSharedPreferences("ui", MODE_PRIVATE).getBoolean("tsOff", resources.configuration.smallestScreenWidthDp < 600)

    override fun onDestroy() {
        if (KeepAliveService.voiceBlocked === safetyVoiceBlocked) KeepAliveService.voiceBlocked = null
        if (KeepAliveService.safetyDisplay === safetyDisplay) KeepAliveService.safetyDisplay = null
        stopLive()
        if (isFinishing && !isChangingConfigurations) {
            try { stopService(Intent(this, KeepAliveService::class.java)) } catch (e: Exception) {}
        }
        if (!isChangingConfigurations && tsOffOnExit()) {
            try {
                sendBroadcast(Intent("com.tailscale.ipn.DISCONNECT_VPN").setClassName("com.tailscale.ipn", "com.tailscale.ipn.IPNReceiver"))
            } catch (e: Exception) {
            }
        }
        destroyed = true
        stopLocation()
        pairStop()
        main.removeCallbacks(checkRunnable)
        main.removeCallbacksAndMessages(null)
        try {
            unregisterReceiver(installReceiver)
        } catch (e: Exception) {
        }
        try {
            unregisterReceiver(pkgReceiver)
        } catch (e: Exception) {
        }
        try {
            netCallback?.let { (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it) }
        } catch (e: Exception) {
        }
        netCallback = null
        ioExec.shutdown()
        aiExec.shutdown()
        abandonFocus()
        abandonSpeakFocus()
        recognizer?.destroy()
        recognizer = null
        stopK100()
        k100Exec.shutdownNow()
        tts?.shutdown()
        tts = null
        try {
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        } catch (e: Exception) {
        }
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        startLocation()
        refreshSafetyService()
        pushSafetySetting()
        js("onNativePerms", JSONObject().put("ok", hasLocation()))
    }

    // ---------- 권한 ----------

    private fun granted(p: String): Boolean =
        checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED

    private fun hasLocation(): Boolean =
        granted(Manifest.permission.ACCESS_FINE_LOCATION) ||
            granted(Manifest.permission.ACCESS_COARSE_LOCATION)

    private fun hasAll(): Boolean =
        hasLocation() && granted(Manifest.permission.RECORD_AUDIO)

    // ---------- 화면(JS) 호출 ----------

    private fun js(fn: String, obj: JSONObject) {
        if (destroyed) return
        main.post {
            if (!destroyed) try {
                web.evaluateJavascript("window.$fn && window.$fn(${obj})", null)
            } catch (e: Exception) {
            }
        }
    }

    // ---------- 화면 불러오기 (내려받은 최신 화면이 있으면 그것을, 없으면 내장 화면) ----------

    private fun metaInt(html: String, name: String, def: Int): Int {
        val m = Regex("name=\"$name\" content=\"(\\d+)\"").find(html)
        return m?.groupValues?.get(1)?.toIntOrNull() ?: def
    }

    private fun uiBuildOf(html: String): Int = metaInt(html, "ui-build", 0)

    private fun minNativeOf(html: String): Int = metaInt(html, "min-native", 1)

    private fun installedVersionCode(): Int = try {
        packageManager.getPackageInfo(packageName, 0).longVersionCode.toInt()
    } catch (e: Exception) {
        1
    }

    private fun uiFile(): File = File(File(filesDir, "ui"), "index.html")

    private fun loadUi() {
        val bundled = assets.open("index.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        var html = bundled
        uiSource = "내장"
        curUi = uiBuildOf(bundled)
        val f = uiFile()
        if (f.exists()) {
            try {
                val o = f.readText()
                if (uiBuildOf(o) > curUi && minNativeOf(o) <= installedVersionCode()) {
                    html = o
                    uiSource = "내려받음"
                    curUi = uiBuildOf(o)
                } else {
                    f.delete()
                }
            } catch (e: Exception) {
                f.delete()
            }
        }
        uiOkFlag = false
        uiLoadId += 1
        val myId = uiLoadId
        val fromDownload = uiSource == "내려받음"
        val buildNo = curUi
        stopLive(notify = false)
        web.loadDataWithBaseURL("file:///android_asset/", html, "text/html", "utf-8", null)
        if (fromDownload) {
            // 내려받은 화면이 15초 안에 정상 시작 신호를 못 주면 버리고 내장 화면으로 되돌린다.
            main.postDelayed({
                if (myId == uiLoadId && !uiOkFlag) {
                    getSharedPreferences("upd", MODE_PRIVATE).edit().putInt("badUi", buildNo).apply()
                    f.delete()
                    loadUi()
                }
            }, 15000)
        }
    }

    // ---------- 자동 업데이트 ----------

    private fun upd(state: String, msg: String, version: Int) {
        js(
            "onNativeUpdate",
            JSONObject().put("state", state).put("msg", msg).put("version", version)
        )
    }

    private fun openConn(url: String, net: android.net.Network? = null): HttpURLConnection {
        val c = (if (net != null) net.openConnection(URL(url)) else URL(url).openConnection()) as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.setRequestProperty("Cache-Control", "no-cache")
        c.setRequestProperty("User-Agent", "carAssistant")
        return c
    }

    private fun httpGetVia(url: String, net: android.net.Network?): ByteArray {
        val c = openConn(url, net)
        try {
            if (c.responseCode != 200) throw RuntimeException("HTTP ${c.responseCode}")
            return c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
    }

    private fun httpGet(url: String): ByteArray {
        // 업데이트 확인·화면 다운로드는 VPN을 거치지 않는 망을 먼저 쓰고, 실패하면 기본 경로로 돌아간다.
        val net = try { plainNetwork() } catch (e: Exception) { null }
        if (net != null) {
            try {
                return httpGetVia(url, net)
            } catch (e: Exception) {
            }
        }
        return httpGetVia(url, null)
    }

    private fun downloadVia(url: String, dest: File, net: android.net.Network?, onProgress: (Int) -> Unit) {
        dest.parentFile?.mkdirs()
        val tmp = File(dest.path + ".tmp")
        val c = openConn(url, net)
        try {
            if (c.responseCode != 200) throw RuntimeException("HTTP ${c.responseCode}")
            val total = c.contentLengthLong
            c.inputStream.use { ins ->
                tmp.outputStream().use { out ->
                    val buf = ByteArray(32768)
                    var read = 0L
                    var lastPct = -10
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        read += n
                        if (total > 0) {
                            val p = (read * 100 / total).toInt()
                            if (p - lastPct >= 10) {
                                lastPct = p
                                onProgress(p)
                            }
                        }
                    }
                }
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) throw RuntimeException("파일 저장 실패")
        } catch (e: Exception) {
            try { tmp.delete() } catch (e2: Exception) {}
            throw e
        } finally {
            c.disconnect()
        }
    }

    private fun download(url: String, dest: File, onProgress: (Int) -> Unit) {
        val net = try { plainNetwork() } catch (e: Exception) { null }
        if (net != null) {
            try {
                downloadVia(url, dest, net, onProgress)
                return
            } catch (e: Exception) {
            }
        }
        downloadVia(url, dest, null, onProgress)
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(65536)
            while (true) {
                val n = ins.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 새 화면 내려받기: 압축본이 있으면 그것을 받는다(약 1/3 크기). */
    private fun fetchUi(j: JSONObject): String {
        val gz = j.optString("uiGzUrl", "")
        if (gz.isNotEmpty()) {
            try {
                return GZIPInputStream(ByteArrayInputStream(httpGet(gz))).use { String(it.readBytes(), Charsets.UTF_8) }
            } catch (e: Exception) {
                // 압축본을 못 받으면 원본으로 받는다
            }
        }
        return String(httpGet(j.getString("uiUrl")), Charsets.UTF_8)
    }

    private fun checkUpdates(manual: Boolean) {
        if (destroyed) return
        if (checking) {
            if (manual) upd("none", "확인하는 중입니다", 0)
            return
        }
        checking = true
        lastCheckAt = System.currentTimeMillis()
        ioExec.execute {
            var ok = false
            try {
                val j = JSONObject(String(httpGet(versionUrl), Charsets.UTF_8))
                val nativeV = j.optInt("native", 0)
                val uiV = j.optInt("ui", 0)
                val minNative = j.optInt("minNative", 1)
                val inst = installedVersionCode()
                val pr = updPrefs()
                val bad = pr.getInt("badUi", -1)

                // 1) 화면 업데이트: 조용히 내려받아, 음성 명령·설정 화면을 쓰고 있지 않을 때 적용한다.
                var uiUpdated = false
                if (uiV > curUi && uiV != bad && minNative <= inst) {
                    val html = fetchUi(j)
                    val want = j.optString("uiSha", "")
                    if (want.isNotEmpty() && sha256(html.toByteArray(Charsets.UTF_8)) != want) {
                        throw RuntimeException("받은 화면 파일이 손상되었습니다")
                    }
                    if (html.length > 5000 && html.contains("</html>") &&
                        uiBuildOf(html) == uiV && minNativeOf(html) <= inst
                    ) {
                        val f = uiFile()
                        f.parentFile?.mkdirs()
                        val tmp = File(f.path + ".tmp")
                        tmp.writeText(html)
                        if (f.exists()) f.delete()
                        if (!tmp.renameTo(f)) throw RuntimeException("화면 파일 저장 실패")
                        uiUpdated = true
                    }
                }

                // 2) 앱 업데이트: 한 번만 내려받고(이미 받은 파일은 다시 받지 않는다), 정차 중에 설치를 자동으로 시작한다.
                if (nativeV > inst) {
                    val dest = apkDest()
                    val size = j.optLong("apkSize", 0L)
                    val have = pr.getInt("apkVer", 0) == nativeV && dest.exists() &&
                        dest.length() > 100_000 && (size <= 0L || dest.length() == size)
                    if (!have) {
                        updState = "새 버전 내려받는 중"
                        upd("downloading", "", nativeV)
                        download(j.getString("apkUrl"), dest) { p -> upd("downloading", "$p%", nativeV) }
                        val want = j.optString("apkSha", "")
                        if (dest.length() < 100_000 || (size > 0L && dest.length() != size) ||
                            (want.isNotEmpty() && sha256(dest) != want)
                        ) {
                            dest.delete()
                            throw RuntimeException("받은 설치 파일이 올바르지 않습니다")
                        }
                        pr.edit().putInt("apkVer", nativeV).apply()
                    }
                    apkFile = dest
                    updState = "설치 대기 (v$nativeV)"
                    upd("ready", "", nativeV)
                    main.post {
                        if (manual) { // 직접 확인을 눌렀으면 기다리지 않고 바로 설치를 시작한다
                            autoPromptedVer = nativeV
                            installUpdate(true)
                        } else {
                            tryAutoInstall(nativeV)
                        }
                    }
                } else {
                    updState = if (uiUpdated) "화면 업데이트됨" else "최신 버전"
                    if (manual) upd("none", "최신 버전입니다", inst)
                    main.post { offerPendingApk() }
                }
                if (uiUpdated) main.post { if (manual) loadUi() else applyUiWhenIdle(0) }
                ok = true
            } catch (e: Exception) {
                updState = "확인 실패"
                if (manual) upd("error", "업데이트 확인 실패: ${e.message}", 0)
            } finally {
                main.post { afterCheck(ok) }
            }
        }
    }

    private val busyJs = "(function(){try{return (window.uiBusy&&window.uiBusy())?1:0}catch(e){return 0}})()"

    /** 새 화면은 사용 중(음성 명령·설정 화면)이 아닐 때 바꾼다. 최대 10분 기다린다. */
    private fun applyUiWhenIdle(tries: Int) {
        web.evaluateJavascript(busyJs) { r ->
            if (r == "1" && tries < 30) main.postDelayed({ applyUiWhenIdle(tries + 1) }, 20_000) else loadUi()
        }
    }

    /** 앱이 새 버전으로 바뀐 뒤 처음 켜졌을 때 한 번 알린다. */
    private fun announceUpdated() {
        val pr = updPrefs()
        val now = installedVersionCode()
        val seen = pr.getInt("seenVer", 0)
        if (seen != now) {
            pr.edit().putInt("seenVer", now).apply()
            if (seen != 0 && now > seen) upd("updated", "앱을 v$now(으)로 업데이트했습니다", now)
        }
    }

    /**
     * 새 버전 설치를 자동으로 시작한다. 운전 중에 설치 창이 뜨지 않도록,
     * 비서 화면이 앞에 있고 · 차가 서 있고 · 통화나 음성 명령 중이 아닐 때까지 기다린다.
     */
    private fun tryAutoInstall(v: Int, tries: Int = 0) {
        if (destroyed) return
        if (autoPromptedVer == v) return
        if (tries == 0) {
            if (installWaitVer == v) return
            installWaitVer = v
            stillCount = 0
        }
        val f = apkFile
        if (f == null || !f.exists() || v <= installedVersionCode()) {
            installWaitVer = 0
            return
        }
        val l = lastLoc
        val moving = l != null && System.currentTimeMillis() - lastLocAt < 15_000 && l.hasSpeed() && l.speed > 1.5f
        if (!inFront || moving || inCall()) {
            stillCount = 0
            if (tries < 480) main.postDelayed({ tryAutoInstall(v, tries + 1) }, 15_000) else installWaitVer = 0
            return
        }
        stillCount += 1
        if (stillCount < 2) { // 15초 이상 계속 서 있을 때만
            main.postDelayed({ tryAutoInstall(v, tries + 1) }, 15_000)
            return
        }
        web.evaluateJavascript(busyJs) { r ->
            if (r == "1") {
                stillCount = 0
                main.postDelayed({ tryAutoInstall(v, tries + 1) }, 15_000)
            } else {
                autoPromptedVer = v
                installWaitVer = 0
                installUpdate(true)
            }
        }
    }

    private fun suPath(): String? =
        listOf("/system/xbin/su", "/system/bin/su", "/sbin/su", "/su/bin/su", "/vendor/bin/su")
            .firstOrNull { try { File(it).exists() } catch (e: Exception) { false } }

    /** 관리자 권한(root)이 열려 있는 기기라면 확인 창 없이 설치한다. 안 되면 false. */
    private fun rootInstall(f: File): Boolean {
        val su = suPath() ?: return false
        return try {
            val p = ProcessBuilder(su, "-c", "cat '${f.absolutePath}' | pm install -r -S ${f.length()}")
                .redirectErrorStream(true).start()
            val out = StringBuilder()
            val t = Thread {
                try {
                    out.append(p.inputStream.bufferedReader().readText())
                } catch (e: Exception) {
                }
            }
            t.start()
            if (!p.waitFor(90, TimeUnit.SECONDS)) {
                p.destroy()
                return false
            }
            t.join(2000)
            out.contains("Success")
        } catch (e: Exception) {
            false
        }
    }

    private val installReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val conf = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (conf != null) {
                        conf.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        try {
                            startActivity(conf)
                        } catch (e: Exception) {
                            upd("error", "설치 화면을 열지 못했습니다", 0)
                        }
                    }
                }
                PackageInstaller.STATUS_SUCCESS -> upd("done", "설치 완료", 0)
                PackageInstaller.STATUS_FAILURE_ABORTED -> {
                    updState = "설치 대기"
                    upd("ready", "설치를 취소했습니다. 나중에 '지금 설치'를 누르면 됩니다", 0)
                }
                else -> upd(
                    "error",
                    "설치 실패: " + (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""),
                    0
                )
            }
        }
    }

    private fun installUpdate(auto: Boolean = false) {
        if (destroyed) return
        val f = apkFile
        if (f == null || !f.exists()) {
            upd("error", "설치할 파일이 없습니다. 업데이트 확인을 먼저 해 주세요", 0)
            return
        }
        if (!packageManager.canRequestPackageInstalls()) {
            upd("needPermission", "이 앱의 '출처를 알 수 없는 앱 설치'를 허용한 뒤 다시 눌러 주세요", 0)
            if (auto) return // 자동으로는 설정 화면을 띄우지 않는다. 버튼을 누르면 연다.
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                )
            } catch (e: Exception) {
            }
            return
        }
        ioExec.execute {
            try {
                if (suPath() != null) {
                    upd("installing", "새 버전을 설치하는 중입니다", 0)
                    if (rootInstall(f)) return@execute
                }
                val pi = packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
                params.setAppPackageName(packageName)
                if (Build.VERSION.SDK_INT >= 31) {
                    params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
                val id = pi.createSession(params)
                val s = pi.openSession(id)
                f.inputStream().use { ins ->
                    s.openWrite("carAssistant", 0, f.length()).use { out ->
                        ins.copyTo(out)
                        s.fsync(out)
                    }
                }
                val intent = Intent(actionInstall).setPackage(packageName)
                val pending = PendingIntent.getBroadcast(
                    this, id, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                upd("installing", "새 버전 설치 창이 뜨면 '설치'를 눌러 주세요", 0)
                s.commit(pending.intentSender)
                s.close()
            } catch (e: Exception) {
                upd("error", "설치 시작 실패: ${e.message}", 0)
            }
        }
    }

    // ---------- 위치 ----------

    private fun locJson(l: Location): JSONObject {
        val o = JSONObject()
        o.put("lat", l.latitude)
        o.put("lon", l.longitude)
        o.put("acc", l.accuracy.toDouble())
        o.put("speed", if (l.hasSpeed()) l.speed.toDouble() else JSONObject.NULL)
        o.put("bearing", if (l.hasBearing()) l.bearing.toDouble() else JSONObject.NULL)
        o.put("alt", if (l.hasAltitude()) l.altitude else JSONObject.NULL)
        o.put("provider", l.provider ?: "")
        o.put("time", l.time)
        return o
    }

    private fun pushLocation() {
        val l = lastLoc ?: return
        js("onNativeLocation", locJson(l))
    }

    @SuppressLint("MissingPermission")
    private fun startLocation() {
        if (!hasLocation()) return
        stopLocation()
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        locMgr = lm
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                lastLoc = location
                lastLocAt = System.currentTimeMillis()
                pushLocation()
            }

            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {
            }
        }
        locListener = listener
        val providers = try {
            lm.allProviders
        } catch (e: Exception) {
            emptyList<String>()
        }
        for (p in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
            if (!providers.contains(p)) continue
            try {
                // GPS는 2초마다, 통신을 쓰는 네트워크 위치는 GPS가 안 잡힐 때를 대비해 30초마다만 받는다.
                if (p == LocationManager.GPS_PROVIDER) {
                    lm.requestLocationUpdates(p, 2000L, 0f, listener, Looper.getMainLooper())
                } else {
                    lm.requestLocationUpdates(p, 30_000L, 200f, listener, Looper.getMainLooper())
                }
                val last = lm.getLastKnownLocation(p)
                val cur = lastLoc
                if (last != null && (cur == null || last.time > cur.time)) {
                    lastLoc = last
                    lastLocAt = System.currentTimeMillis()
                }
            } catch (e: Exception) {
                // 권한 부족 또는 공급자 오류: 진단 화면에서 확인
            }
        }
        if (lastLoc != null) pushLocation()
    }

    private fun stopLocation() {
        val l = locListener
        if (l != null) {
            try {
                locMgr?.removeUpdates(l)
            } catch (e: Exception) {
            }
        }
        locListener = null
    }

    // ---------- 음성 출력 ----------

    private fun ttsPrefs() = getSharedPreferences("tts", MODE_PRIVATE)

    // 저장된 목소리·빠르기·높이를 적용한다
    private fun applyTtsPrefs() {
        val t = tts ?: return
        val p = ttsPrefs()
        val vn = p.getString("voice", "") ?: ""
        if (vn.isNotEmpty()) try {
            t.voices?.firstOrNull { it.name == vn }?.let {
                val r = t.setVoice(it)
                js("onNativeTtsVoice", JSONObject().put("want", vn).put("res", r).put("now", try { t.voice?.name ?: "" } catch (e: Exception) { "" }))
            }
        } catch (e: Exception) {
        }
        t.setSpeechRate(p.getFloat("rate", 1.0f))
        t.setPitch(p.getFloat("pitch", 1.0f))
    }

    private fun initTts() {
        try {
            val eng = ttsPrefs().getString("engine", "") ?: ""
            val has = eng.isNotEmpty() && try {
                packageManager.getPackageInfo(eng, 0); true
            } catch (e: Exception) {
                false
            }
            // 엔진에 따라 생성 도중에 바로 불리는 경우가 있어, tts 변수가 채워진 뒤에 처리한다
            val gen = ++ttsGen
            val onInit = TextToSpeech.OnInitListener { status -> main.post {
                if (gen != ttsGen || destroyed) return@post
                ttsReady = status == TextToSpeech.SUCCESS
                if (ttsReady) {
                    ttsKo = tts?.setLanguage(Locale.KOREAN) ?: -99
                    applyTtsPrefs()
                    js("onNativeTtsReady", JSONObject().put("ko", ttsKo))
                    tts?.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            js("onNativeTtsDone", JSONObject().put("id", utteranceId ?: ""))
                            main.post { if (utteranceId == speakUttId) abandonSpeakFocus() }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            js("onNativeTtsDone", JSONObject().put("id", utteranceId ?: ""))
                            main.post { if (utteranceId == speakUttId) abandonSpeakFocus() }
                        }

                        override fun onStop(utteranceId: String?, interrupted: Boolean) {
                            js("onNativeTtsDone", JSONObject().put("id", utteranceId ?: "").put("stop", true))
                            main.post { if (utteranceId == speakUttId) abandonSpeakFocus() }
                        }
                    })
                }
            } }
            tts = if (has) TextToSpeech(this, onInit, eng) else TextToSpeech(this, onInit)
        } catch (e: Exception) {
            ttsReady = false
        }
    }

    private fun ttsInfo(): String {
        val o = JSONObject()
        val t = tts
        o.put("ready", ttsReady).put("ko", ttsKo)
        val p = ttsPrefs()
        o.put("rate", p.getFloat("rate", 1.0f).toDouble()).put("pitch", p.getFloat("pitch", 1.0f).toDouble())
        try {
            o.put("engine", t?.defaultEngine ?: "")
            val cur = p.getString("engine", "") ?: ""
            o.put("chosen", cur)
            val ea = org.json.JSONArray()
            t?.engines?.forEach { ea.put(JSONObject().put("p", it.name).put("n", it.label)) }
            o.put("engines", ea)
            val va = org.json.JSONArray()
            t?.voices?.filter { it.locale?.language == "ko" }?.sortedBy { it.name }?.forEach {
                va.put(
                    JSONObject().put("name", it.name).put("q", it.quality)
                        .put("net", it.isNetworkConnectionRequired)
                        .put("inst", !(it.features?.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) ?: false))
                )
            }
            o.put("voices", va)
            o.put("voice", try { t?.voice?.name ?: "" } catch (e: Exception) { "" })
        } catch (e: Exception) {
            o.put("err", e.message ?: "")
        }
        o.put("googleTts", try { packageManager.getPackageInfo("com.google.android.tts", 0); true } catch (e: Exception) { false })
        o.put("k100Status", k100Last).put("k100Url", k100LastUrl)
        return o.toString()
    }

    private var speakFocusReq: AudioFocusRequest? = null
    private var speakFocusHeld = false
    private val speakFocusRelease = Runnable { abandonSpeakFocus() }
    private var speakSeq = 0
    private var speakUttId = ""

    private fun holdSpeakFocus() {
        KeepAliveService.stopSafetySpeech()
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            if (speakFocusReq == null) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
                speakFocusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener { }
                    .build()
            }
            if (!speakFocusHeld) {
                speakFocusHeld = am.requestAudioFocus(speakFocusReq!!) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            }
        } catch (e: Exception) {
        }
        main.removeCallbacks(speakFocusRelease)
        main.postDelayed(speakFocusRelease, 90000)
    }

    private fun abandonSpeakFocus() {
        main.removeCallbacks(speakFocusRelease)
        if (!speakFocusHeld) return
        speakFocusHeld = false
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            speakFocusReq?.let { am.abandonAudioFocusRequest(it) }
        } catch (e: Exception) {
        }
    }

    // ---------- k100 음성 (사용자 서버의 TTS, Tailscale 안쪽) ----------
    // 주소는 헤르메스 주소의 호스트에 포트 8801을 붙여 만든다(코드에 주소를 박지 않는다). 헤르메스를 Tailscale 주소로 쓸 때만 켜진다.
    private val k100Exec = Executors.newSingleThreadExecutor()
    @Volatile private var k100Gen = 0
    @Volatile private var k100Track: android.media.AudioTrack? = null
    @Volatile private var k100DownUntil = 0L  // 서버가 응답하지 않았을 때 20초 건너뛰어 지연을 막는다 (VPN 꺼짐은 제외)
    @Volatile private var k100Last = "아직 시도 안 함"
    @Volatile private var k100LastUrl = ""
    @Volatile private var k100ToastAt = 0L

    private fun k100Url(): String {
        if (!useHermes() || !hIsTail()) return ""
        val h = try { Uri.parse(hUrl()).host ?: "" } catch (e: Exception) { "" }
        return if (h.isEmpty()) "" else "http://$h:8801/v1/audio/speech"
    }

    private fun k100SkipReason(): String = when {
        aiProv() != "hermes" -> "건너뜀: AI가 헤르메스가 아님 (${aiProv()})"
        hUrl().isEmpty() || hKey().isEmpty() -> "건너뜀: 헤르메스 주소 또는 키 없음"
        !hIsTail() -> "건너뜀: Tailscale 주소(100.x / *.ts.net)가 아님"
        else -> "건너뜀: 헤르메스 주소 파싱 실패"
    }

    private fun stopK100() {
        k100Gen++
        try { k100Track?.let { it.pause(); it.flush() } } catch (e: Exception) { }
    }

    /** WAV(RIFF)의 fmt·data 청크를 찾아 [sampleRate, channels, bitsPerSample, fmt]을 돌려준다.
        스트리밍 WAV는 data 청크 길이를 -1(0xFFFFFFFF)로 보내므로 data 청크에서는 음수 크기를 허용한다. */
    private fun parseWav(inp: InputStream): IntArray? {
        try {
            val riff = ByteArray(12)
            var n = 0
            while (n < 12) { val r = inp.read(riff, n, 12 - n); if (r < 0) { k100Last = "WAV 헤더 부족 (${n}B)"; return null }; n += r }
            if (String(riff, 0, 4, Charsets.US_ASCII) != "RIFF" || String(riff, 8, 4, Charsets.US_ASCII) != "WAVE") {
                val hex = riff.take(8).joinToString("") { "%02x".format(it) }
                k100Last = "RIFF/WAVE 아님 (head=$hex)"
                return null
            }
            var sr = 0; var ch = 0; var bits = 0; var afmt = 0
            val h = ByteArray(8)
            while (true) {
                n = 0
                while (n < 8) { val r = inp.read(h, n, 8 - n); if (r < 0) { k100Last = "WAV 청크 EOF (fmt=$afmt sr=$sr)"; return null }; n += r }
                val id = String(h, 0, 4, Charsets.US_ASCII)
                val size = java.nio.ByteBuffer.wrap(h, 4, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).int
                if (id == "data") {
                    if (sr == 0 || ch == 0 || bits == 0) { k100Last = "WAV data가 fmt보다 먼저 옴"; return null }
                    return intArrayOf(sr, ch, bits, afmt)
                }
                if (size < 0) { k100Last = "WAV 청크 크기 오류 ($id=$size)"; return null }
                if (id == "fmt ") {
                    val take = minOf(size, 40)
                    val body = ByteArray(take)
                    n = 0
                    while (n < take) { val r = inp.read(body, n, take - n); if (r < 0) { k100Last = "WAV fmt 읽기 실패"; return null }; n += r }
                    if (size > take && !skipBytes(inp, size - take)) { k100Last = "WAV fmt 스킵 실패"; return null }
                    if (take < 16) { k100Last = "WAV fmt 너무 짧음 ($take)"; return null }
                    val bb = java.nio.ByteBuffer.wrap(body).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    val fmt = bb.getShort(0).toInt() and 0xFFFF
                    ch = bb.getShort(2).toInt() and 0xFFFF
                    sr = bb.getInt(4)
                    bits = bb.getShort(14).toInt() and 0xFFFF
                    afmt = if (fmt == 0xFFFE && take >= 26) (bb.getShort(24).toInt() and 0xFFFF) else fmt
                    if (afmt != 1 && afmt != 3) { k100Last = "미지원 WAV 포맷 (fmt=$fmt afmt=$afmt bits=$bits)"; return null }
                } else {
                    if (!skipBytes(inp, size + (size and 1))) { k100Last = "WAV $id 스킵 실패 ($size)"; return null }
                }
            }
        } catch (e: Throwable) {
            k100Last = "WAV 파싱 예외: ${e.javaClass.simpleName}: ${e.message ?: ""}"
            return null
        }
    }

    private fun skipBytes(inp: InputStream, len: Int): Boolean {
        var left = len
        val junk = ByteArray(1024)
        while (left > 0) {
            val r = inp.read(junk, 0, minOf(left, junk.size))
            if (r < 0) return false
            left -= r
        }
        return true
    }

    /** k100으로 읽는다. 시작도 못 하고 실패하면 false를 돌려줘 호출한 쪽이 기본 음성으로 되돌아가게 한다 */
    private fun k100Play(url: String, text: String, gen: Int): Boolean {
        var track: android.media.AudioTrack? = null
        var c: HttpURLConnection? = null
        try {
            c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 3000; c.readTimeout = 15000
            c.requestMethod = "POST"; c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.outputStream.use { it.write(JSONObject().put("input", text).put("response_format", "wav").toString().toByteArray()) }
            if (c.responseCode != 200) {
                val err = try { c.errorStream?.bufferedReader()?.readText()?.take(120)?.trim() ?: "" } catch (_: Throwable) { "" }
                k100Last = "HTTP ${c.responseCode}" + if (err.isNotEmpty()) ": $err" else ""
                return false
            }
            val inp = c.inputStream
            val wav = parseWav(inp) ?: return false
            val sr = wav[0]; val ch = wav[1]; val bits = wav[2]; val afmt = wav[3]
            val enc = when {
                afmt == 1 && bits == 16 -> android.media.AudioFormat.ENCODING_PCM_16BIT
                afmt == 3 && bits == 32 -> android.media.AudioFormat.ENCODING_PCM_FLOAT
                else -> {
                    k100Last = "오디오 규격 미지원 (fmt=$afmt ${sr}Hz ${ch}ch ${bits}bit)"
                    return false
                }
            }
            if (ch !in 1..2 || sr !in 8000..48000) {
                k100Last = "오디오 규격 미지원 (${sr}Hz ${ch}ch ${bits}bit)"
                return false
            }
            val mask = if (ch == 2) android.media.AudioFormat.CHANNEL_OUT_STEREO else android.media.AudioFormat.CHANNEL_OUT_MONO
            val min = android.media.AudioTrack.getMinBufferSize(sr, mask, enc)
            if (min <= 0) {
                k100Last = "AudioTrack 버퍼 오류 (min=$min)"
                return false
            }
            val bps = bits / 8
            // 출력 경로는 기기 TTS와 같은 미디어(USAGE_MEDIA)다. USAGE_ASSISTANT로 보내면 차량 헤드유닛의
            // '음성 안내' 볼륨이 0이거나 다른 스피커로 빠져 소리가 안 들릴 수 있다.
            track = android.media.AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(android.media.AudioFormat.Builder().setSampleRate(sr).setEncoding(enc).setChannelMask(mask).build())
                .setBufferSizeInBytes(maxOf(min, sr * ch * bps / 2)).setTransferMode(android.media.AudioTrack.MODE_STREAM).build()
            track.setVolume(1.0f)
            // 한 샘플 프레임 크기(ch * bps 바이트)의 배수로 읽어야 채널이 어긋나지 않는다
            val frame = ch * bps
            val buf = ByteArray(8192 - (8192 % frame))
            var started = false
            // 네트워크는 아무 크기(홀수 바이트 포함)로 쪼개 보내지만 AudioTrack은 프레임 배수만 받는다.
            // 프레임에 못 미친 나머지 바이트는 버퍼 앞에 남겨 다음 읽기와 이어 붙인다.
            var have = 0
            while (true) {
                val r = inp.read(buf, have, buf.size - have)
                if (r < 0) break
                if (gen != k100Gen) return true
                have += r
                val n = have - (have % frame)
                if (n == 0) continue
                if (!started) { started = true; k100Track = track; track.play() }
                var off = 0
                while (off < n) {
                    val w = track.write(buf, off, n - off)
                    if (w <= 0) throw RuntimeException("AudioTrack write $w")
                    off += w
                }
                have -= n
                if (have > 0) System.arraycopy(buf, n, buf, 0, have)
            }
            if (!started) { k100Last = "오디오 데이터 없음 (빈 응답)"; return false }
            k100Last = "성공 (${sr}Hz ${ch}ch ${bits}bit)"
            // 남은 소리가 다 나올 때까지 기다린다
            var last = -1; var same = 0
            while (gen == k100Gen && same < 6) {
                val p = track.playbackHeadPosition
                if (p == last) same++ else { same = 0; last = p }
                Thread.sleep(120)
            }
            return true
        } catch (e: Throwable) {
            val playing = track?.let { k100Track === it } == true
            k100Last = (if (playing) "재생 중 오류: " else "") + "${e.javaClass.simpleName}: ${e.message ?: "연결 실패"}"
            return track?.let { k100Track === it } == true  // 소리가 이미 나갔다면 되돌아가지 않는다
        } finally {
            try { c?.disconnect() } catch (e: Throwable) { }
            try { track?.let { if (k100Track === it) k100Track = null; it.release() } } catch (e: Throwable) { }
        }
    }

    private fun speak(text: String) {
        if (liveSession != null) return
        val u = k100Url()
        if (u.isEmpty()) {
            k100Last = k100SkipReason()
            k100LastUrl = hUrl()
        } else {
            k100LastUrl = u
        }
        if (u.isNotEmpty() && text.length <= 500 && System.currentTimeMillis() >= k100DownUntil) {
            val id = "cmd-" + (++speakSeq)
            speakUttId = id
            holdSpeakFocus()
            try { tts?.stop() } catch (e: Exception) { }
            stopK100()
            val gen = k100Gen
            k100Exec.execute {
                // 폰에서는 앱을 끌 때 Tailscale을 끊으므로, 막 켰을 때는 VPN이 아직 연결 중일 수 있다.
                // 이때는 연결을 요청하고 잠깐 기다린다. 그래도 꺼져 있으면 서버 탓이 아니니 건너뛰기 시간을 두지 않는다.
                if (vpnOff()) ensureVpn(2500)
                val vpnDown = vpnOff()
                val ok = if (vpnDown || gen != k100Gen) {
                    if (vpnDown) k100Last = "Tailscale VPN 꺼짐 → 기기 음성"
                    false
                } else try { k100Play(u, text, gen) } catch (e: Throwable) {
                    k100Last = "${e.javaClass.simpleName}: ${e.message ?: "오류"}"
                    false
                }
                main.post {
                    if (destroyed) return@post
                    js("onK100Status", JSONObject().put("status", k100Last).put("url", k100LastUrl))
                    if (!ok && gen == k100Gen) {
                        if (!vpnDown) k100DownUntil = System.currentTimeMillis() + 20000
                        val now = System.currentTimeMillis()
                        if (now - k100ToastAt > 20000) {
                            k100ToastAt = now
                            Toast.makeText(applicationContext, "k100 실패 → 기기음성: $k100Last", Toast.LENGTH_LONG).show()
                        }
                        speakSystem(text, id)  // k100 서버에 못 닿으면 기존 음성으로
                    } else if (gen == k100Gen) {
                        js("onNativeTtsDone", JSONObject().put("id", id))
                        if (id == speakUttId) abandonSpeakFocus()
                    } else {
                        js("onNativeTtsDone", JSONObject().put("id", id).put("stop", true))
                    }
                }
            }
            return
        }
        if (u.isNotEmpty() && text.length > 500) k100Last = "건너뜀: 문장 500자 초과 (${text.length}자)"
        js("onK100Status", JSONObject().put("status", k100Last).put("url", k100LastUrl))
        stopK100()
        speakSystem(text, null)
    }

    private fun speakSystem(text: String, reuseId: String?) {
        val t = tts
        if (ttsReady && ttsKo >= 0 && t != null) {
            val id = reuseId ?: ("cmd-" + (++speakSeq))
            speakUttId = id
            holdSpeakFocus()
            if (t.speak(text, TextToSpeech.QUEUE_FLUSH, null, id) != TextToSpeech.SUCCESS) abandonSpeakFocus()
        }
    }

    // ---------- 음성 인식 ----------

    private fun speechError(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "네트워크 시간 초과"
        SpeechRecognizer.ERROR_NETWORK -> "네트워크 오류 (인식 서버에 연결하지 못함)"
        SpeechRecognizer.ERROR_AUDIO -> "마이크 입력 오류"
        SpeechRecognizer.ERROR_SERVER -> "인식 서버 오류"
        SpeechRecognizer.ERROR_CLIENT -> "인식기 오류"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "말씀이 들리지 않았습니다"
        SpeechRecognizer.ERROR_NO_MATCH -> "알아듣지 못했습니다"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "인식기가 사용 중입니다"
        11 -> "음성 인식 서비스 연결이 끊겼습니다. 다시 눌러 주세요"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "마이크 권한이 없습니다"
        else -> "알 수 없는 오류($code)"
    }

    private fun speechEvent(type: String, text: String): JSONObject =
        JSONObject().put("type", type).put("text", text)

    private var sttRetry = 0
    private var sttCancelled = false
    @Volatile private var sttIgnoreUntil = 0L  // 이어 듣기를 멈춘 직후 인식기가 보내는 뒤늦은 오류·결과를 무시
    /* 인식 세대: 사용자가 마이크를 새로 누르거나 이어 듣기를 멈출 때(sttGen++) 번호가 올라간다.
       그 전에 예약된 지연 재시도(postDelayed)와 늦게 도착한 콜백은 번호가 달라져 실행되지 않는다. */
    private var sttGen = 0
    /** 지금 듣고 있는 세대 (beginRecognition에서 기록). 콜백이 현재 세대 것인지 비교한다. */
    private var sttListenGen = -1

    /** 취소되었거나, 무시 구간이거나, 이미 지난 세대의 콜백이면 true (뒤늦은 신호를 JS로 보내지 않는다) */
    private fun staleListen(): Boolean =
        sttCancelled || sttListenGen != sttGen || System.currentTimeMillis() < sttIgnoreUntil
    private val focusRelease = Runnable { abandonFocus() }
    private var ducked = false
    private var focusReq: AudioFocusRequest? = null
    private var focusHeld = false
    private var resumePending = false

    // 소리 처리 설정 (차량 라디오가 어떤 방식에 반응하는지 시험하려고 선택 가능하게 둔다)
    //  duck: 0 그대로 / 1 볼륨 0으로 낮췄다가 복구 / 2 오디오 포커스 / 3 볼륨을 30%로만 낮췄다가 복구
    //  resume: 인식이 끝난 뒤 '재생' 미디어 키를 보내 라디오를 다시 켜 보기
    private fun audioDuck(): Int = getSharedPreferences("audio", MODE_PRIVATE).getInt("duck", 3)
    private fun audioResume(): Boolean = getSharedPreferences("audio", MODE_PRIVATE).getBoolean("resume", false)

    private fun requestFocus() {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        try {
            when (audioDuck()) {
                1 -> if (!ducked) {
                    val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    if (cur > 0) {
                        getSharedPreferences("upd", MODE_PRIVATE).edit()
                            .putInt("savedVol", cur).putBoolean("ducking", true).apply()
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
                        ducked = true
                    }
                }
                2 -> if (!focusHeld) {
                    if (focusReq == null) {
                        val attrs = AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ASSISTANT)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                        focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                            .setAudioAttributes(attrs)
                            .setOnAudioFocusChangeListener { }
                            .build()
                    }
                    focusHeld = am.requestAudioFocus(focusReq!!) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
                }
                3 -> if (!ducked) {
                    val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
                    val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
                    val target = maxOf(1, max * 30 / 100)
                    if (cur > target) {
                        getSharedPreferences("upd", MODE_PRIVATE).edit()
                            .putInt("savedVol", cur).putBoolean("ducking", true).apply()
                        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
                        ducked = true
                    }
                }
            }
        } catch (e: Exception) {
        }
        if (audioResume()) resumePending = true
        main.removeCallbacks(focusRelease)
        main.postDelayed(focusRelease, 25000)
    }

    private fun abandonFocus() {
        recognitionBusy = false
        main.removeCallbacks(focusRelease)
        val pr = getSharedPreferences("upd", MODE_PRIVATE)
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (ducked || pr.getBoolean("ducking", false)) {
            ducked = false
            pr.edit().putBoolean("ducking", false).apply()
            try {
                val saved = pr.getInt("savedVol", -1)
                if (saved > 0) am.setStreamVolume(AudioManager.STREAM_MUSIC, saved, 0)
            } catch (e: Exception) {
            }
        }
        if (focusHeld) {
            focusHeld = false
            try {
                focusReq?.let { am.abandonAudioFocusRequest(it) }
            } catch (e: Exception) {
            }
        }
        if (resumePending) {
            resumePending = false
            // 복구가 끝난 뒤 잠깐 있다가 '재생' 키를 보낸다.
            main.postDelayed({
                try {
                    val t = android.os.SystemClock.uptimeMillis()
                    am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, 0))
                    am.dispatchMediaKeyEvent(KeyEvent(t, t, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY, 0))
                } catch (e: Exception) {
                }
            }, 500)
        }
    }

    private fun beep() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            main.postDelayed({ tg.release() }, 400)
        } catch (e: Exception) {
        }
    }

    private fun newRecognizer(): SpeechRecognizer {
        val r = SpeechRecognizer.createSpeechRecognizer(this)
        r.setRecognitionListener(object : RecognitionListener {
            override fun onReadyForSpeech(params: Bundle?) {
                if (staleListen()) return
                js("onNativeSpeech", speechEvent("ready", ""))
            }

            override fun onBeginningOfSpeech() {}
            override fun onRmsChanged(rmsdB: Float) {}
            override fun onBufferReceived(buffer: ByteArray?) {}
            override fun onEndOfSpeech() {
                if (staleListen()) return
                js("onNativeSpeech", speechEvent("end", ""))
            }

            override fun onError(error: Int) {
                if (staleListen()) return
                // 11: 인식 서비스 연결 끊김, 5: 인식기 오류, 8: 사용 중 -> 인식기를 새로 만들어 한 번 자동 재시도
                if ((error == 11 || error == SpeechRecognizer.ERROR_CLIENT ||
                        error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) && sttRetry < 1
                ) {
                    sttRetry += 1
                    resetRecognizer()
                    // 취소·새 질문으로 세대가 바뀌면 이 재시도는 살아나지 않는다.
                    val g = sttGen
                    main.postDelayed({ if (g == sttGen && !sttCancelled) startListening() }, 600)
                    return
                }
                if (error == 11) resetRecognizer()
                abandonFocus()
                js("onNativeSpeech", speechEvent("error", speechError(error)))
            }

            override fun onResults(results: Bundle?) {
                if (staleListen()) return
                sttRetry = 0
                abandonFocus()
                val list = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = if (list != null && list.isNotEmpty()) list[0] else ""
                js("onNativeSpeech", speechEvent("result", text))
            }

            override fun onPartialResults(partialResults: Bundle?) {
                if (staleListen()) return
                val list = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                val text = if (list != null && list.isNotEmpty()) list[0] else ""
                if (text.isNotEmpty()) js("onNativeSpeech", speechEvent("partial", text))
            }

            override fun onEvent(eventType: Int, params: Bundle?) {}
        })
        return r
    }

    private fun resetRecognizer() {
        try {
            recognizer?.destroy()
        } catch (e: Exception) {
        }
        recognizer = null
    }

    private fun startListening(fromUser: Boolean = false) {
        if (liveSession != null) return
        if (fromUser) {
            sttRetry = 0
            sttCancelled = false
            sttIgnoreUntil = 0L
            sttGen++  // 새로 누른 질문: 앞서 예약된 재시도·늦은 콜백은 무효가 된다
        } else if (System.currentTimeMillis() < sttIgnoreUntil) {
            sttIgnoreUntil = 0L  // 이어 듣기를 다시 시작하면 무시 구간 해제
        }
        val gen = sttGen
        if (!granted(Manifest.permission.RECORD_AUDIO)) {
            js("onNativeSpeech", speechEvent("error", "마이크 권한이 없습니다"))
            requestPermissions(perms, reqCode)
            return
        }
        if (sttCancelled && !fromUser) return
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            js("onNativeSpeech", speechEvent("error", "이 기기에는 음성 인식 서비스가 없습니다"))
            return
        }
        // 인식기는 한 번 만들어 재사용한다. 매번 destroy 후 바로 새로 만들면 서비스 연결이 끊긴다.
        val r = recognizer ?: newRecognizer().also { recognizer = it }
        try {
            r.cancel()
        } catch (e: Exception) {
        }
        KeepAliveService.stopSafetySpeech()
        recognitionBusy = true
        if (fromUser) {
            beep()
            main.postDelayed({
                if (gen != sttGen || sttCancelled) return@postDelayed  // 그 사이 취소·새 질문이 들어옴
                requestFocus()
                beginRecognition(r, gen)
            }, 350)
        } else {
            requestFocus()
            beginRecognition(r, gen)
        }
    }

    private fun beginRecognition(r: SpeechRecognizer, gen: Int = sttGen) {
        if (sttCancelled || gen != sttGen) return
        sttListenGen = gen  // 이 세대의 콜백만 JS로 보낸다
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        // 말이 느린 사람도 중간에 끊기지 않게: 말 사이 쉬는 시간을 더 오래 기다린다 (인식기가 무시하면 화면 쪽 이어받기가 보완)
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 3000L)
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 2500L)
        try {
            r.startListening(i)
        } catch (e: Exception) {
            if (sttCancelled || gen != sttGen) return
            recognitionBusy = false
            resetRecognizer()
            js("onNativeSpeech", speechEvent("error", "인식기를 시작하지 못했습니다"))
        }
    }

    // ---------- 핸들 리모컨·차량 버튼 점검 ----------

    private fun keyEmit(src: String, e: KeyEvent) {
        if (e.repeatCount > 0) return
        val dev = try {
            InputDevice.getDevice(e.deviceId)?.name ?: "id${e.deviceId}"
        } catch (ex: Exception) {
            "id${e.deviceId}"
        }
        js(
            "onNativeKey",
            JSONObject()
                .put("src", src)
                .put("name", KeyEvent.keyCodeToString(e.keyCode))
                .put("code", e.keyCode)
                .put("scan", e.scanCode)
                .put("action", if (e.action == KeyEvent.ACTION_DOWN) "DOWN" else "UP")
                .put("dev", dev)
        )
    }

    /** 전화 통화 중(일반 통화·블루투스 통화·벨 울림)인지 */
    private fun inCall(): Boolean {
        return try {
            // SYU 블루투스 허브 통화(4=벨, 5=통화)는 AudioManager/TelephonyManager에 안 잡힐 수 있다.
            if (btHubOk && (btState == 4 || btState == 5)) return true
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val m = am.mode
            if (m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_IN_COMMUNICATION || m == AudioManager.MODE_RINGTONE) true
            else {
                val tm = getSystemService(Context.TELEPHONY_SERVICE) as android.telephony.TelephonyManager
                tm.callState != android.telephony.TelephonyManager.CALL_STATE_IDLE
            }
        } catch (e: Exception) {
            false
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (keyProbe) keyEmit("key", event)
        // 전화 걸기 확인 중: 핸들 통화 버튼 = 전화 걸기, 통화 종료 버튼 = 취소
        if (dialPending && (event.keyCode == KeyEvent.KEYCODE_CALL || event.keyCode == KeyEvent.KEYCODE_ENDCALL)) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                dialPending = false
                js("onHwKey", JSONObject().put("key", if (event.keyCode == KeyEvent.KEYCODE_CALL) "call" else "end"))
            }
            return true
        }
        // 전화 종료 버튼(통화 중이 아닐 때): 뒤로 가기 역할. 맨 처음 화면이면 비서 앱을 닫고 이전 앱으로 간다.
        if (!keyProbe && event.keyCode == KeyEvent.KEYCODE_ENDCALL && inFront && !inCall()) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                js("onEndKey", JSONObject())
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun startMediaSession() {
        if (mediaSession != null) return
        try {
            val ms = MediaSession(this, "carAssistant")
            ms.setCallback(object : MediaSession.Callback() {
                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                    @Suppress("DEPRECATION")
                    val ke = mediaButtonIntent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    if (ke != null) keyEmit("media", ke)
                    return true
                }
            })
            ms.setPlaybackState(
                PlaybackState.Builder()
                    .setState(PlaybackState.STATE_PLAYING, 0, 1f)
                    .setActions(PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or PlaybackState.ACTION_PLAY_PAUSE)
                    .build()
            )
            ms.isActive = true
            mediaSession = ms
        } catch (e: Exception) {
            mediaSession = null
        }
    }

    private fun stopMediaSession() {
        try {
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (e: Exception) {
        }
        mediaSession = null
    }

    private fun setKeyProbe(on: Boolean) {
        keyProbe = on
        if (on) startMediaSession() else stopMediaSession()
    }

    // ---------- AI (오픈라우터 무료 모델) ----------
    // 키는 이 기기의 앱 전용 저장소에만 두고, 화면(JS)에는 넘기지 않는다. 호출도 네이티브에서 한다.

    private fun aiKey(): String = getSharedPreferences("ai", MODE_PRIVATE).getString("key", "") ?: ""

    // ---------- 헤르메스 에이전트 (사용자 서버, Tailscale 안쪽) ----------
    private fun aiPrefs() = getSharedPreferences("ai", MODE_PRIVATE)
    private fun aiProv(): String = aiPrefs().getString("prov", "or") ?: "or"
    private fun hUrl(): String = aiPrefs().getString("hurl", "") ?: ""
    private fun hKey(): String = aiPrefs().getString("hkey", "") ?: ""
    private fun useHermes() = aiProv() == "hermes" && hUrl().isNotEmpty() && hKey().isNotEmpty()

    // 주소를 OpenAI 호환 기본 주소(.../v1)로 맞춘다. 사용자가 /v1을 붙였든 안 붙였든 같게 동작해야 한다.
    private fun hBase(): String {
        var u = hUrl().trim().trimEnd('/')
        if (u.isEmpty()) return ""
        if (u.endsWith("/chat/completions")) u = u.removeSuffix("/chat/completions").trimEnd('/')
        if (!Regex("/v[0-9]+$").containsMatchIn(u)) u += "/v1"
        return u
    }

    // 헤르메스 주소가 Tailscale 주소(100.64~127.x.x.x 또는 *.ts.net)인지 — 이때는 VPN이 켜져 있어야 연결된다
    private fun hIsTail(): Boolean {
        val h = try { Uri.parse(hUrl()).host ?: "" } catch (e: Exception) { "" }
        if (h.isEmpty()) return false
        if (h.endsWith(".ts.net")) return true
        val p = h.split(".").mapNotNull { it.toIntOrNull() }
        return p.size == 4 && p[0] == 100 && p[1] in 64..127
    }

    private fun vpnOff(): Boolean = hIsTail() && !vpnUp()

    private var liveSession: LiveSession? = null
    private var liveFocus: AudioFocusRequest? = null
    private var liveTimeout: Runnable? = null

    private fun liveError(id: Int, reason: String) {
        js("onNativeLive", JSONObject().put("session", id).put("type", "error").put("msg", reason))
    }

    private fun liveHost(): String? {
        if (!hIsTail()) return null
        val host = Uri.parse(hUrl()).host ?: return null
        return host.takeIf {
            it.matches(Regex("([a-zA-Z0-9-]+\\.)+ts\\.net")) ||
                (android.net.InetAddresses.isNumericAddress(it) && ':' !in it)
        }
    }

    private fun startLive(id: Int, system: String) {
        val key = hKey()
        val host = liveHost()
        val reason = when {
            !inFront -> "앱 화면에서 라이브 모드를 시작해 주세요."
            aiProv() != "hermes" -> "라이브 모드는 AI 제공자로 헤르메스를 선택해야 사용할 수 있습니다."
            key.isBlank() -> "헤르메스 API 키를 입력해 주세요."
            host == null -> "라이브 모드에는 헤르메스의 Tailscale 주소가 필요합니다."
            !granted(Manifest.permission.RECORD_AUDIO) -> "마이크 권한을 허용한 뒤 라이브를 다시 눌러 주세요."
            else -> null
        }
        if (reason != null) {
            liveError(id, reason)
            if (inFront && !granted(Manifest.permission.RECORD_AUDIO)) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), reqCode)
            }
            return
        }
        stopLive()
        sttGen++
        sttCancelled = true
        sttRetry = 0
        runCatching { recognizer?.cancel() }
        stopK100()
        runCatching { tts?.stop() }
        abandonFocus()
        abandonSpeakFocus()
        KeepAliveService.stopSafetySpeech()
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(LiveSession.attributes)
            .setOnAudioFocusChangeListener({ change ->
                // 길안내 음성처럼 잠깐 뺏기는 건(일시 손실) 무시하고, 다른 앱이 완전히 가져갈 때만 끝낸다
                if (change == AudioManager.AUDIOFOCUS_LOSS && liveSession?.id == id) {
                    stopLive()
                    liveError(id, "다른 앱에서 오디오를 사용해 라이브 대화를 종료했습니다.")
                }
            }, main)
            .build()
        if (runCatching { audio.requestAudioFocus(focus) }.getOrNull() != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            liveError(id, "라이브 대화에 필요한 오디오 포커스를 얻지 못했습니다.")
            return
        }
        liveFocus = focus
        val session = LiveSession(id) { source, message ->
            main.post {
                if (liveSession !== source) return@post
                when (message.optString("type")) {
                    "ready" -> clearLiveTimeout()
                    "end" -> {
                        stopLive(sendStop = false)
                        return@post
                    }
                    "error" -> {
                        stopLive(sendStop = false, notify = false)
                        liveError(id, message.optString("msg").replace(key, "••••")
                            .ifBlank { "라이브 서버에서 오류가 발생했습니다." })
                        return@post
                    }
                }
                js("onNativeLive", message.put("session", id))
            }
        }
        liveSession = session
        val timeout = Runnable {
            if (liveSession === session) {
                stopLive(notify = false)
                liveError(id, "라이브 서버의 준비 응답이 오지 않았습니다.")
            }
        }
        liveTimeout = timeout
        main.postDelayed(timeout, 15000)
        Thread {
            ensureVpn(2500)
            val vpnUnavailable = vpnOff()
            main.post {
                if (liveSession !== session) return@post
                val failed = when {
                    !useHermes() || host != liveHost() || key != hKey() ->
                        "헤르메스 연결 설정이 바뀌었습니다. 라이브를 다시 시작해 주세요."
                    vpnUnavailable -> "Tailscale VPN이 꺼져 있습니다. 연결한 뒤 다시 시도해 주세요."
                    else -> try {
                        session.connect("ws://$host:8803/live", key, system)
                        null
                    } catch (_: Exception) {
                        "라이브 서버에 연결하지 못했습니다."
                    }
                }
                if (failed != null) {
                    stopLive(notify = false)
                    liveError(id, failed)
                }
            }
        }.start()
    }

    private fun clearLiveTimeout() {
        liveTimeout?.let { main.removeCallbacks(it) }
        liveTimeout = null
    }

    private fun stopLive(sendStop: Boolean = true, notify: Boolean = true) {
        val session = liveSession ?: return
        liveSession = null
        clearLiveTimeout()
        session.close(sendStop)
        val audio = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        liveFocus?.let { runCatching { audio.abandonAudioFocusRequest(it) } }
        liveFocus = null
        if (notify) js("onNativeLive", JSONObject().put("session", session.id).put("type", "end"))
    }
    private var hSid = ""
    private var hSidAt = 0L

    // 암호화되지 않은 http 주소는 Tailscale(100.64.0.0/10)·집/사무실 내부망·*.ts.net에만 허용한다
    private fun hermesUrlError(u: String): String {
        val uri = try { Uri.parse(u) } catch (e: Exception) { null } ?: return "주소 형식이 올바르지 않습니다"
        val sc = uri.scheme ?: ""
        val host = uri.host ?: return "주소 형식이 올바르지 않습니다"
        if (sc == "https") return ""
        if (sc != "http") return "http:// 또는 https:// 로 시작해야 합니다"
        if (host.endsWith(".ts.net")) return ""
        val p = host.split(".").mapNotNull { it.toIntOrNull() }
        if (p.size == 4) {
            if (p[0] == 100 && p[1] in 64..127) return ""
            if (p[0] == 10 || (p[0] == 192 && p[1] == 168) || (p[0] == 172 && p[1] in 16..31)) return ""
        }
        return "암호화되지 않은 http 주소는 Tailscale(100.x.x.x)이나 내부망 주소만 쓸 수 있습니다"
    }

    // SYU 시스템 서비스(com.syu.ms)의 라디오 모듈(1번)로 명령을 보낸다. 라디오 앱이 쓰는 방식과 같다 (분석한 인터페이스: IRemoteToolkit/IRemoteModule)
    private val modCache = HashMap<Int, android.os.IBinder>()
    private var tkBinder: android.os.IBinder? = null
    private var tkConn: android.content.ServiceConnection? = null

    @Synchronized
    private fun radioModule(code: Int = 1): android.os.IBinder? {
        modCache[code]?.let { if (it.isBinderAlive) return it }
        if (tkBinder?.isBinderAlive != true) {
            tkBinder = null
            try { tkConn?.let { unbindService(it) } } catch (e: Exception) {}
            modCache.clear()
            connectToolkit()
        }
        val tk = tkBinder ?: return null
        val d = android.os.Parcel.obtain(); val r = android.os.Parcel.obtain()
        return try {
            d.writeInterfaceToken("com.syu.ipc.IRemoteToolkit")
            d.writeInt(code)
            tk.transact(1, d, r, 0)
            r.readException()
            val b = r.readStrongBinder()
            if (b != null) modCache[code] = b
            b
        } catch (e: Throwable) { null } finally { d.recycle(); r.recycle() }
    }

    private fun connectToolkit() {
        val latch = java.util.concurrent.CountDownLatch(1)
        val conn = object : android.content.ServiceConnection {
            override fun onServiceConnected(n: android.content.ComponentName?, b: android.os.IBinder?) {
                tkBinder = b
                latch.countDown()
            }
            override fun onServiceDisconnected(n: android.content.ComponentName?) { tkBinder = null; modCache.clear() }
        }
        tkConn = conn
        val i = Intent("com.syu.ms.toolkit").setClassName("com.syu.ms", "app.ToolkitService")
        val ok = try { bindService(i, conn, Context.BIND_AUTO_CREATE) } catch (e: Throwable) { false }
        if (ok) latch.await(4, java.util.concurrent.TimeUnit.SECONDS)
    }

    // spec: "코드" 또는 "코드:값,값" (예: "0", "13:3,9310")
    private fun radioCtl(spec: String): String {
        return try {
            var body = spec
            var modNo = 1
            if (body.startsWith("@")) { modNo = body.substring(1, body.indexOf('/')).toInt(); body = body.substring(body.indexOf('/') + 1) }
            var strs: Array<String>? = null
            if (body.contains("::")) { val sp = body.split("::", limit = 2); body = sp[0]; strs = sp[1].split("|").toTypedArray() }
            val parts = body.split(":")
            val code = parts[0].trim().toInt()
            val ints = if (parts.size > 1) parts[1].split(",").map { it.trim().toInt() }.toIntArray() else null
            val mod = radioModule(modNo) ?: return "시스템 서비스에 연결하지 못했습니다"
            val d = android.os.Parcel.obtain(); val r = android.os.Parcel.obtain()
            try {
                d.writeInterfaceToken("com.syu.ipc.IRemoteModule")
                d.writeInt(code)
                d.writeIntArray(ints)
                d.writeFloatArray(null)
                d.writeStringArray(strs)
                mod.transact(1, d, r, 0)
                r.readException()
            } finally { d.recycle(); r.recycle() }
            "보냄: $spec"
        } catch (e: Throwable) {
            "실패: " + e.javaClass.simpleName + " " + (e.message ?: "")
        }
    }




    // VPN(테일스케일)을 거치지 않는 인터넷 망으로 직접 접속한다 (날씨·위치 이름 조회용)
    private fun plainNetwork(): android.net.Network? {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        var fallback: android.net.Network? = null
        for (n in cm.allNetworks) {
            val c = cm.getNetworkCapabilities(n) ?: continue
            if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            if (c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return n
            if (fallback == null) fallback = n
        }
        return fallback
    }
    private fun httpGetOnce(url: String, net: android.net.Network?, quick: Boolean = false): JSONObject {
        val c = (if (net != null) net.openConnection(URL(url)) else URL(url).openConnection()) as HttpURLConnection
        try {
            // 첫 시도는 짧게 끊어야 화면 쪽 제한 시간 안에 다른 경로로 다시 시도할 수 있다
            if (quick) { c.connectTimeout = 5000; c.readTimeout = 7000 } else { c.connectTimeout = 8000; c.readTimeout = 10000 }
            c.setRequestProperty("User-Agent", "carAssistant")
            val code = c.responseCode
            val st = if (code in 200..299) c.inputStream else c.errorStream
            val body = st?.bufferedReader()?.use { it.readText().take(400000) } ?: ""
            return JSONObject().put("status", code).put("body", body).put("via", if (net != null) "plain" else "default")
        } finally { try { c.disconnect() } catch (e: Throwable) {} }
    }
    // VPN 제외 망으로 먼저 시도하고, 그 망에 붙을 수 없거나(EPERM 등) 실패하면 기본 경로로 다시 시도한다
    private fun httpGetPlain(url: String): JSONObject {
        val net = try { plainNetwork() } catch (e: Throwable) { null }
        if (net != null) {
            try { return httpGetOnce(url, net, true) } catch (e: Throwable) { /* 아래에서 기본 경로로 재시도 */ }
        }
        return httpGetOnce(url, null)
    }

    // 연결 점검: 날씨 서버 등에 접속해 보고, VPN을 거치는 경로와 VPN을 거치지 않는 경로를 각각 시험한다
    private fun netCheckRun(): String {
        val sb = StringBuilder()
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        val nets = cm.allNetworks.toList()
        sb.append("VPN 켜짐: ").append(vpnUp()).append("\n")
        val act = cm.activeNetwork
        for (n in nets) {
            val c = cm.getNetworkCapabilities(n) ?: continue
            val t = when { c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) -> "VPN"; c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"; c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "모바일"; c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "유선"; else -> "기타" }
            sb.append("망 ").append(t).append(if (n == act) " (기본)" else "").append(if (c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED)) " · 인터넷 확인됨" else " · 인터넷 미확인").append("\n")
        }
        val targets = listOf("날씨" to "https://api.open-meteo.com/v1/forecast?latitude=36.59&longitude=128.19&current=temperature_2m", "구글" to "https://www.google.com/generate_204")
        fun probe(label: String, url: String, net: android.net.Network?) {
            val t0 = System.currentTimeMillis()
            val r = try {
                val c = (if (net != null) net.openConnection(URL(url)) else URL(url).openConnection()) as HttpURLConnection
                c.connectTimeout = 8000; c.readTimeout = 8000
                val code = c.responseCode; c.disconnect(); "HTTP $code"
            } catch (e: Throwable) { e.javaClass.simpleName + " " + (e.message ?: "").take(60) }
            sb.append(label).append(": ").append(r).append(" (").append(System.currentTimeMillis() - t0).append("ms)\n")
        }
        for ((nm, u) in targets) {
            probe("$nm · 기본 경로", u, null)
            for (n in nets) {
                val c = cm.getNetworkCapabilities(n) ?: continue
                if (c.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)) continue
                if (!c.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
                probe("$nm · VPN 제외 경로", u, n)
            }
        }
        sb.append("팁: 차량 설정 > 네트워크 > VPN > Tailscale에서 '항상 켜기'를 켜 두면 시동 때 VPN이 꺼지는 문제를 줄일 수 있습니다.\n")
        return sb.toString()
    }

    // ===== 차량 블루투스 허브 (모듈 2번) =====
    // BT 앱과 같은 방식: 콜백을 등록해 두면 전화 상태(9)·번호(8)·전화번호부(22)·통화기록(35)·문자(50)가 업데이트로 들어온다.
    private val btExec = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val btBook = java.util.Collections.synchronizedList(ArrayList<Array<String>>())
    private val btRecs = java.util.Collections.synchronizedList(ArrayList<Array<String>>())
    private val btLast = java.util.Collections.synchronizedMap(LinkedHashMap<Int, String>())
    private var btPbap = -1
    private var btNumber = ""
    @Volatile private var btState = -1
    @Volatile private var btHubOk = false
    private var btRingSeq = 0

    private val btBinder = object : android.os.Binder() {
        override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean {
            if (code == 1) {
                try {
                    data.enforceInterface("com.syu.ipc.IModuleCallback")
                    val c = data.readInt(); val ints = data.createIntArray(); data.createFloatArray(); val strs = data.createStringArray()
                    btUpdate(c, ints, strs)
                } catch (e: Throwable) {}
                reply?.writeNoException()
                return true
            }
            if (code == android.os.IBinder.INTERFACE_TRANSACTION) { reply?.writeString("com.syu.ipc.IModuleCallback"); return true }
            return super.onTransact(code, data, reply, flags)
        }
    }

    private fun btUpdate(c: Int, ints: IntArray?, strs: Array<String?>?) {
        try { btLast[c] = "ints=" + (ints?.joinToString(",") ?: "-") + " strs=" + (strs?.joinToString("|") ?: "-") } catch (e: Throwable) {}
        when (c) {
            22 -> if (strs != null && strs.size >= 2) btBook.add(arrayOf(strs[0] ?: "", strs[1] ?: ""))
            29 -> if (ints != null && ints.isNotEmpty()) btPbap = ints[0]
            35 -> if (ints != null && ints.isNotEmpty() && strs != null && strs.size >= 3) {
                val o = if (strs.size >= 4) 1 else 0
                btRecs.add(arrayOf(ints[0].toString(), strs[o] ?: "", strs[o + 1] ?: "", strs[o + 2] ?: ""))
            }
            8 -> if (strs != null && strs.isNotEmpty()) btNumber = (strs[0] ?: "").replace(Regex("[^0-9+]"), "")
            9 -> if (ints != null && ints.isNotEmpty()) {
                val st = ints[0]; val prev = btState; btState = st
                if (st >= 2 && prev < 2) {
                    js("onBtConnected", JSONObject())
                    btExec.execute { try { Thread.sleep(4000); callLogSyncRun() } catch (e: Throwable) {} }
                } else if (st < 2 && prev >= 2) js("onBtDisconnected", JSONObject())
                if (st == 4) {
                    val seq = ++btRingSeq
                    Thread { try { Thread.sleep(900) } catch (e: Throwable) {}; if (seq == btRingSeq && btState == 4) js("onBtRing", JSONObject().put("num", btNumber)) }.start()
                } else if (prev == 4 || prev == 5) { btRingSeq++; js("onBtCallEnd", JSONObject().put("state", st)) }
            }
            50 -> if (strs != null && strs.size >= 3) {
                js("onBtSms", JSONObject().put("name", strs[0] ?: "").put("num", strs[1] ?: "").put("text", strs[2] ?: ""))
            }
        }
    }

    @Synchronized
    private fun btHubStart(): Boolean {
        if (btHubOk && modCache[2]?.isBinderAlive == true) return true
        val mod = radioModule(2) ?: return false
        for (cd in 0 until 100) {
            val d = android.os.Parcel.obtain(); val r = android.os.Parcel.obtain()
            try {
                d.writeInterfaceToken("com.syu.ipc.IRemoteModule")
                d.writeStrongBinder(btBinder); d.writeInt(cd); d.writeInt(1)
                mod.transact(3, d, r, 0)
            } catch (e: Throwable) {} finally { d.recycle(); r.recycle() }
        }
        btHubOk = true
        return true
    }

    // ===== 차량 음원 (메인 모듈 0번) =====
    // 라디오 앱과 같은 방식: 0번(U_APP_ID) 콜백으로 지금 소리를 내는 음원 번호를 받는다. 1이면 라디오. 헤드유닛이 아니면 -1 그대로다.
    @Volatile private var soundSource = -1
    private var sourceModule: android.os.IBinder? = null
    private val sourceWatching = java.util.concurrent.atomic.AtomicBoolean(false)
    private val sourceBinder = object : android.os.Binder() {
        override fun onTransact(code: Int, data: android.os.Parcel, reply: android.os.Parcel?, flags: Int): Boolean {
            if (code != 1) return super.onTransact(code, data, reply, flags)
            try {
                data.enforceInterface("com.syu.ipc.IModuleCallback")
                if (data.readInt() == 0) data.createIntArray()?.firstOrNull()?.let {
                    soundSource = it
                    android.util.Log.i("SafetyGuide", "차량 음원 $it")
                }
            } catch (e: Throwable) {}
            return true
        }
    }

    /** 앱이 앞에 올 때마다 부른다. 이미 받고 있으면 아무것도 하지 않고, 시동 직후 서비스가 없으면 잠시 뒤 다시 시도한다. */
    private fun watchSoundSource() {
        if (sourceModule?.isBinderAlive == true || !sourceWatching.compareAndSet(false, true)) return
        soundSource = -1
        Thread {
            for (n in 0 until 8) {
                if (destroyed || registerSoundSource()) break
                try { Thread.sleep(15000) } catch (e: Throwable) {}
            }
            sourceWatching.set(false)
        }.start()
    }

    private fun registerSoundSource(): Boolean {
        val mod = radioModule(0) ?: return false
        val d = android.os.Parcel.obtain(); val r = android.os.Parcel.obtain()
        return try {
            d.writeInterfaceToken("com.syu.ipc.IRemoteModule")
            d.writeStrongBinder(sourceBinder); d.writeInt(0); d.writeInt(1)
            mod.transact(3, d, r, 0)
            r.readException()
            sourceModule = mod
            true
        } catch (e: Throwable) { false } finally { d.recycle(); r.recycle() }
    }

    private val btTrying = java.util.concurrent.atomic.AtomicBoolean(false)
    private fun btHubKeepTrying() {
        if (!btTrying.compareAndSet(false, true)) return
        Thread {
            var n = 0
            while (n < 8 && !btHubStart()) { n++; try { Thread.sleep(15000) } catch (e: Throwable) {} }
            btTrying.set(false)
        }.start()
    }

    private fun waitQuiet(sizeOf: () -> Int, quietSec: Int, maxSec: Int, emptyMaxSec: Int) {
        var last = -1; var still = 0; var waited = 0
        while (waited < maxSec) {
            Thread.sleep(1000); waited++
            val n = sizeOf()
            if (n == last) still++ else { still = 0; last = n }
            if (n > 0 && still >= quietSec) break
            if (n == 0 && waited >= emptyMaxSec) break
        }
    }

    // 전화번호부 내려받기 (명령 26). 최신 목록만 돌려준다 (누적하지 않음)
    private fun contactSyncRun(): JSONObject {
        if (!btHubStart()) return JSONObject().put("err", "블루투스 모듈에 연결하지 못했습니다")
        btBook.clear(); btPbap = -1
        radioCtl("@2/26")
        waitQuiet({ btBook.size }, 5, 60, 20)
        val arr = org.json.JSONArray()
        synchronized(btBook) { for (b in btBook) {
            var nm = b[0]; if (nm.endsWith("/H") || nm.endsWith("/M")) nm = nm.substringBefore("/")
            arr.put(JSONObject().put("n", nm).put("p", b[1].replace(Regex("[^0-9+]"), "")))
        } }
        return JSONObject().put("list", arr).put("pbap", btPbap)
    }

    // 통화기록 내려받기 (명령 35). 형식: 종류(1·2·3), 이름, 번호, 시각
    private fun callLogSyncRun() {
        if (!btHubStart()) { js("onNativeCalls", JSONObject().put("err", "블루투스 모듈에 연결하지 못했습니다")); return }
        btRecs.clear()
        radioCtl("@2/35")
        waitQuiet({ btRecs.size }, 3, 25, 12)
        val arr = org.json.JSONArray()
        synchronized(btRecs) { for (b in btRecs) arr.put(JSONObject().put("t", b[0].toIntOrNull() ?: 0).put("n", b[1]).put("p", b[2].replace(Regex("[^0-9+]"), "")).put("d", b[3])) }
        js("onNativeCalls", JSONObject().put("list", arr))
    }

    // GitHub Contents API로 파일 올리기 (스트리밍 base64라 큰 APK도 메모리를 적게 쓴다)
    private fun ghPutFile(repo: String, token: String, path: String, msg: String, file: File): String {
        return try {
            val url = "https://api.github.com/repos/$repo/contents/$path"
            var sha: String? = null
            try {
                val g = URL(url).openConnection() as HttpURLConnection
                g.setRequestProperty("Authorization", "Bearer $token")
                g.setRequestProperty("Accept", "application/vnd.github+json")
                if (g.responseCode == 200) sha = JSONObject(String(g.inputStream.readBytes())).optString("sha")
                g.disconnect()
            } catch (e: Exception) {}
            val head = ("{\"message\":" + JSONObject.quote(msg) + (if (!sha.isNullOrEmpty()) ",\"sha\":\"$sha\"" else "") + ",\"content\":\"").toByteArray(Charsets.UTF_8)
            val tail = "\"}".toByteArray(Charsets.UTF_8)
            val n = file.length()
            val b64len = 4L * ((n + 2) / 3)
            val c = URL(url).openConnection() as HttpURLConnection
            c.requestMethod = "PUT"
            c.connectTimeout = 15000; c.readTimeout = 240000
            c.doOutput = true
            c.setFixedLengthStreamingMode(head.size + b64len + tail.size)
            c.setRequestProperty("Authorization", "Bearer $token")
            c.setRequestProperty("Accept", "application/vnd.github+json")
            c.outputStream.use { o ->
                o.write(head)
                file.inputStream().buffered().use { ins ->
                    val buf = ByteArray(3 * 16384)
                    while (true) {
                        var got = 0
                        while (got < buf.size) { val r = ins.read(buf, got, buf.size - got); if (r < 0) break; got += r }
                        if (got <= 0) break
                        o.write(android.util.Base64.encode(buf, 0, got, android.util.Base64.NO_WRAP))
                        if (got < buf.size) break
                    }
                }
                o.write(tail)
            }
            val code = c.responseCode
            c.disconnect()
            if (code in 200..299) "올림" else "실패 $code"
        } catch (e: Throwable) {
            "실패 " + e.javaClass.simpleName + " " + (e.message ?: "")
        }
    }

    // Tailscale VPN이 꺼져 있으면 연결 신호를 보내고 잠시 기다린다 (헤드유닛이 시동 때마다 VPN 앱을 끄는 문제 대응)
    private var tsAt = 0L
    private fun vpnUp(): Boolean = try {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        cm.allNetworks.any { cm.getNetworkCapabilities(it)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN) == true }
    } catch (e: Exception) { false }

    private fun requestTailscaleConnect() {
        try {
            // Tailscale은 브로드캐스트보다 no-UI AutomationActivity가 꺼진 앱을 더 확실히 깨운다.
            startActivity(
                Intent("com.tailscale.ipn.CONNECT_VPN")
                    .setClassName("com.tailscale.ipn", "com.tailscale.ipn.AutomationActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            try {
                sendBroadcast(Intent("com.tailscale.ipn.CONNECT_VPN").setClassName("com.tailscale.ipn", "com.tailscale.ipn.IPNReceiver"))
            } catch (e2: Exception) {
            }
        }
    }

    private fun vpnNoticeOnce() {
        if (vpnNoticeShown || destroyed) return
        vpnNoticeShown = true
        main.post {
            if (!destroyed) {
                try {
                    Toast.makeText(applicationContext, "차에서 Tailscale 앱을 열어 VPN을 켜 주세요", Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                }
            }
        }
    }

    private fun ensureVpn(waitMs: Int) {
        try {
            if (!useHermes()) return
            if (vpnUp()) {
                vpnNoticeShown = false
                return
            }
            val now = System.currentTimeMillis()
            if (now - tsAt > 20000) {
                tsAt = now
                requestTailscaleConnect()
            }
            var w = 0
            while (w < waitMs && !vpnUp()) { Thread.sleep(500); w += 500 }
            if (waitMs > 0) {
                if (vpnUp()) {
                    vpnNoticeShown = false
                } else {
                    vpnNoticeOnce()
                }
            } else {
                main.postDelayed({
                    if (!vpnUp()) {
                        vpnNoticeOnce()
                    } else {
                        vpnNoticeShown = false
                    }
                }, 3500)
            }
        } catch (e: Exception) {
        }
    }

    private fun hermesPost(msgs: JSONArray, timeoutMs: Int): Pair<Int, String> {
        ensureVpn(8000)
        // VPN이 꺼진 채로 두면 연결 시간(10초)을 다 기다린 뒤에야 실패한다. 차 안에서는 바로 알려 준다.
        if (vpnOff()) throw java.net.ConnectException("Tailscale VPN 꺼짐")
        val now = System.currentTimeMillis()
        if (hSid.isEmpty() || now - hSidAt > 15 * 60 * 1000) hSid = "car-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(java.util.Date(now))
        hSidAt = now
        val body = JSONObject().put("model", "hermes-agent").put("messages", msgs)
        val c = URL(hBase() + "/chat/completions").openConnection() as HttpURLConnection
        try {
            c.requestMethod = "POST"
            c.connectTimeout = 10000
            c.readTimeout = timeoutMs
            c.doOutput = true
            c.setRequestProperty("Content-Type", "application/json")
            c.setRequestProperty("Authorization", "Bearer " + hKey())
            c.setRequestProperty("X-Hermes-Session-Id", hSid)
            c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            return Pair(code, stream?.use { String(it.readBytes(), Charsets.UTF_8) } ?: "")
        } finally {
            c.disconnect()
        }
    }

    // 실패 이유를 차 안에서 바로 알아듣게: VPN이 꺼져 있으면 그것부터 알린다
    private fun hermesErr(e: Exception): String {
        val body = when (e) {
            is java.net.SocketTimeoutException -> "헤르메스 응답 시간 초과 — 작업이 길거나 서버가 바쁩니다"
            is java.net.ConnectException, is java.net.NoRouteToHostException, is java.net.UnknownHostException ->
                "헤르메스 서버에 연결하지 못했습니다 — 서버가 꺼져 있거나 주소·포트가 맞지 않습니다"
            else -> "헤르메스 연결 실패: ${e.message}"
        }
        return if (vpnOff()) "Tailscale VPN이 꺼져 있습니다 — 차에서 Tailscale 앱을 먼저 켜 주세요. ($body)" else body
    }

    private fun askHermes(msgs: JSONArray) {
        try {
            val (code, txt) = hermesPost(msgs, 120000)
            if (code == 401 || code == 403) { aiEmit(false, "", "hermes-agent", "헤르메스 키가 맞지 않습니다 ($code)"); return }
            if (code !in 200..299) { aiEmit(false, "", "hermes-agent", "헤르메스 서버 오류 ($code)"); return }
            val content = JSONObject(txt).optJSONArray("choices")
                ?.optJSONObject(0)?.optJSONObject("message")?.optString("content", "") ?: ""
            val clean = content.replace(Regex("(?s)<think>.*?</think>"), "").trim()
            if (clean.isEmpty()) aiEmit(false, "", "hermes-agent", "헤르메스가 빈 응답을 보냈습니다")
            else aiEmit(true, clean, "hermes-agent", "")
        } catch (e: Exception) {
            aiEmit(false, "", "hermes-agent", hermesErr(e))
        }
    }

    private fun hermesTest() {
        val o = JSONObject()
        val t0 = System.currentTimeMillis()
        try {
            ensureVpn(8000)
            val base = hBase().removeSuffix("/v1")
            val c = URL("$base/health").openConnection() as HttpURLConnection
            c.connectTimeout = 8000; c.readTimeout = 8000
            val hc = try { c.responseCode } finally { c.disconnect() }
            o.put("health", hc)
            if (hc !in 200..299) {
                o.put("ok", false).put("err", (if (vpnOff()) "Tailscale VPN이 꺼져 있습니다 — Tailscale 앱을 먼저 켜 주세요. " else "") + "서버 상태 확인 실패 ($hc)")
            } else {
                val msgs = JSONArray().put(JSONObject().put("role", "user").put("content", "연결 확인입니다. '연결됨'이라고만 짧게 답해 주세요."))
                val (code, txt) = hermesPost(msgs, 90000)
                if (code in 200..299) {
                    val content = JSONObject(txt).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")?.optString("content", "") ?: ""
                    o.put("ok", true).put("text", content.replace(Regex("(?s)<think>.*?</think>"), "").trim().take(120))
                } else o.put("ok", false).put("err", if (code == 401 || code == 403) "키가 맞지 않습니다 ($code)" else "서버 오류 ($code)")
            }
        } catch (e: Exception) {
            o.put("ok", false).put("err", hermesErr(e))
        }
        o.put("sec", (System.currentTimeMillis() - t0) / 1000.0)
        js("onNativeHermesTest", o)
    }

    private fun aiEmit(ok: Boolean, text: String, model: String, err: String) {
        js("onNativeAi", JSONObject().put("ok", ok).put("text", text).put("model", model).put("err", err))
    }

    private fun askAi(modelsJson: String, messagesJson: String) {
        if (aiProv() == "hermes") {
            if (!useHermes()) { aiEmit(false, "", "", "헤르메스 주소나 키가 없습니다"); return }
            askHermes(JSONArray(messagesJson))
            return
        }
        val key = aiKey()
        if (key.isEmpty()) {
            aiEmit(false, "", "", "AI 키가 없습니다")
            return
        }
        val models = JSONArray(modelsJson)
        val msgs = JSONArray(messagesJson)
        var lastErr = "응답을 받지 못했습니다"
        for (i in 0 until models.length()) {
            val m = models.getString(i)
            try {
                val body = JSONObject()
                    .put("model", m)
                    .put("messages", msgs)
                    .put("max_tokens", 500)
                    .put("temperature", 0.5)
                val c = URL("https://openrouter.ai/api/v1/chat/completions").openConnection() as HttpURLConnection
                try {
                c.requestMethod = "POST"
                c.connectTimeout = 15000
                c.readTimeout = 40000
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.setRequestProperty("Authorization", "Bearer $key")
                c.setRequestProperty("HTTP-Referer", "https://github.com/kjt7942/carAssistant")
                c.setRequestProperty("X-Title", "carAssistant")
                c.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = c.responseCode
                val stream = if (code in 200..299) c.inputStream else c.errorStream
                val txt = stream?.use { String(it.readBytes(), Charsets.UTF_8) } ?: ""
                if (code == 401 || code == 403) {
                    aiEmit(false, "", m, "AI 키가 올바르지 않거나 막혔습니다 ($code)")
                    return
                }
                if (code !in 200..299) {
                    lastErr = if (code == 429) "무료 사용 한도에 걸렸습니다 (429)" else "서버 오류 ($code)"
                    continue
                }
                val content = JSONObject(txt).optJSONArray("choices")
                    ?.optJSONObject(0)?.optJSONObject("message")?.optString("content", "") ?: ""
                val clean = content.replace(Regex("(?s)<think>.*?</think>"), "").trim()
                if (clean.isEmpty()) {
                    lastErr = "빈 응답 ($m)"
                    continue
                }
                aiEmit(true, clean, m, "")
                return
                } finally {
                    c.disconnect()
                }
            } catch (e: Exception) {
                lastErr = "연결 실패: ${e.message}"
            }
        }
        aiEmit(false, "", "", lastErr)
    }

    // ---------- 화면에서 부르는 기능 ----------

    private val pkgReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, i: Intent?) { appsCache = null }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) appsCache = null
    }

    // 설치된 앱 목록은 만드는 데 1~2초 걸려(헤드유닛) 미리 만들어 두고 10분간 재사용한다 — 첫 음성 명령이 멈칫하지 않게
    @Volatile private var appsCache: String? = null
    @Volatile private var appsAt = 0L
    private fun appsList(force: Boolean): String {
        val c = appsCache
        if (!force && c != null && System.currentTimeMillis() - appsAt < 600000) return c
        val arr = JSONArray()
        try {
            val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val seen = HashSet<String>()
            val list = packageManager.queryIntentActivities(i, 0)
                .map { Pair(it.loadLabel(packageManager).toString(), it.activityInfo.packageName) }
                .sortedBy { it.first.lowercase() }
            for ((label, pkg) in list) {
                if (!seen.add(pkg)) continue
                arr.put(JSONObject().put("n", label).put("p", pkg))
            }
        } catch (e: Exception) {
        }
        val r = arr.toString()
        appsCache = r; appsAt = System.currentTimeMillis()
        return r
    }

    inner class Bridge {
        @JavascriptInterface
        fun liveStart(id: Int, system: String) {
            main.post { if (!destroyed) startLive(id, system) }
        }

        @JavascriptInterface
        fun liveStop(id: Int) {
            main.post { if (liveSession?.id == id) stopLive() }
        }

        @JavascriptInterface
        fun liveMute(id: Int, on: Boolean) {
            main.post { liveSession?.takeIf { it.id == id }?.muted = on }
        }

        @JavascriptInterface
        fun liveToolResult(session: Int, id: String, result: String) {
            main.post { liveSession?.takeIf { it.id == session }?.toolResult(id, result) }
        }

        @JavascriptInterface
        fun listen() {
            main.post { if (inFront) startListening(true) }
        }

        /** 이어 듣기를 그만두고 인식기를 조용히 멈춘다 (오류·결과 신호 없음) */
        @JavascriptInterface
        fun cancelListen() {
            main.post {
                sttGen++  // 이 세대의 지연 재시도·늦은 콜백을 끊는다 (재시도가 살아나 뒤늦게 오류를 보내던 문제)
                sttRetry = 0
                sttIgnoreUntil = System.currentTimeMillis() + 2500
                try { recognizer?.cancel() } catch (e: Exception) {}
                abandonFocus()
            }
        }

        /** 말이 이어질 것 같을 때 신호음 없이 바로 다시 듣는다 */
        @JavascriptInterface
        fun listenMore() {
            main.post { if (inFront) startListening(false) }
        }

        @JavascriptInterface
        fun stopListening() {
            main.post {
                // 사용자가 닫기를 눌렀다: 이후 오는 오류·결과·자동 재시도를 모두 무시한다.
                sttCancelled = true
                try {
                    tts?.stop()
                } catch (e: Exception) {
                }
                stopK100()
                try {
                    recognizer?.cancel()
                } catch (e: Exception) {
                }
                abandonFocus()
                abandonSpeakFocus()
            }
        }

        @JavascriptInterface
        fun cameFromBack(): Boolean {
            val ok = backAt != 0L && System.currentTimeMillis() - backAt < 120_000
            backAt = 0L
            return ok
        }

        @JavascriptInterface
        fun backToPrev(): Boolean {
            return try {
                main.post { moveTaskToBack(true) }
                true
            } catch (e: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun stopSpeaking() {
            main.post {
                try { tts?.stop() } catch (e: Exception) { }
                stopK100()
                abandonSpeakFocus()
            }
        }

        @JavascriptInterface
        fun speak(text: String) {
            main.post { this@MainActivity.speak(text) }
        }

        @JavascriptInterface
        fun hasTtsDone(): Boolean = true

        // ---- 목소리 설정 ----
        @JavascriptInterface
        fun ttsInfo(): String = this@MainActivity.ttsInfo()

        @JavascriptInterface
        fun setTtsEngine(pkg: String) {
            main.post {
                ttsPrefs().edit().putString("engine", pkg).putString("voice", "").apply()
                try { tts?.shutdown() } catch (e: Exception) { }
                tts = null; ttsReady = false; ttsKo = -99
                initTts()
            }
        }

        @JavascriptInterface
        fun setTtsVoice(name: String) {
            main.post {
                ttsPrefs().edit().putString("voice", name).apply()
                if (name.isEmpty()) tts?.setLanguage(Locale.KOREAN) else applyTtsPrefs()
            }
        }

        @JavascriptInterface
        fun setTtsRate(rate: Float, pitch: Float) {
            main.post {
                ttsPrefs().edit().putFloat("rate", rate.coerceIn(0.5f, 2.0f)).putFloat("pitch", pitch.coerceIn(0.5f, 2.0f)).apply()
                applyTtsPrefs()
            }
        }

        @JavascriptInterface
        fun openStore(pkg: String) {
            main.post {
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$pkg")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e2: Exception) {
                    }
                }
            }
        }

        @JavascriptInterface
        fun openTtsSettings() {
            main.post {
                try {
                    startActivity(Intent("com.android.settings.TTS_SETTINGS").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (e: Exception) {
                    try { startActivity(Intent(android.provider.Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e2: Exception) { }
                }
            }
        }

        @JavascriptInterface
        fun canSpeak(): Boolean = ttsReady && ttsKo >= 0

        @JavascriptInterface
        fun requestPerms() {
            main.post { requestPermissions(perms, reqCode) }
        }

        @JavascriptInterface
        fun safetyAlertsEnabled(): Boolean = KeepAliveService.safetyEnabled(this@MainActivity)

        @JavascriptInterface
        fun safetyLocationGranted(): Boolean = granted(Manifest.permission.ACCESS_FINE_LOCATION)

        @JavascriptInterface
        fun setSafetyAlerts(enabled: Boolean) {
            main.post {
                KeepAliveService.saveSafetyEnabled(this@MainActivity, enabled)
                if (enabled && inFront && !safetyLocationGranted()) {
                    requestPermissions(
                        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                        reqCode
                    )
                }
                refreshSafetyService()
                pushSafetySetting()
            }
        }

        @JavascriptInterface
        fun startLocation() {
            main.post { this@MainActivity.startLocation() }
        }

        /** 화면이 정상적으로 시작되었다고 알린다. (내려받은 화면의 안전장치) */
        @JavascriptInterface
        fun uiOk() {
            uiOkFlag = true
        }

        @JavascriptInterface
        fun checkUpdate() {
            main.post { this@MainActivity.checkUpdates(true) }
        }

        @JavascriptInterface
        fun installUpdate() {
            main.post { this@MainActivity.installUpdate() }
        }

        /** 업데이트 뒤 앱을 자동으로 다시 켜려면 '다른 앱 위에 표시' 권한이 필요하다. */
        @JavascriptInterface
        fun canOverlay(): Boolean = try {
            Settings.canDrawOverlays(this@MainActivity)
        } catch (e: Exception) {
            false
        }

        @JavascriptInterface
        fun askOverlay() {
            main.post {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
                } catch (e: Exception) {
                    try {
                        startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
                    } catch (e2: Exception) {
                    }
                }
            }
        }

        @JavascriptInterface
        fun listApps(): String = appsList(false)

        @JavascriptInterface
        fun appsReport(): String {
            val sb = StringBuilder()
            try {
                val pm = packageManager
                val i = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                val seen = HashSet<String>()
                val list = pm.queryIntentActivities(i, 0).sortedBy { it.loadLabel(pm).toString().lowercase() }
                sb.append("# 설치된 앱 (실행 가능) — 이름 | 패키지 | 실행 화면\n")
                for (r in list) {
                    val pkg = r.activityInfo.packageName
                    if (!seen.add(pkg)) continue
                    sb.append(r.loadLabel(pm)).append(" | ").append(pkg).append(" | ").append(r.activityInfo.name).append("\n")
                }
                sb.append("\n# 그 밖의 관련 패키지 (실행 아이콘 없음, syu·車 관련만)\n")
                val keys = listOf("syu", "carlink", "easyconn", "navi", "radio", "mcu", "bt", "uis", "unisoc", "sprd")
                for (pi in pm.getInstalledPackages(0).sortedBy { it.packageName }) {
                    val n = pi.packageName
                    if (seen.contains(n)) continue
                    if (keys.any { n.lowercase().contains(it) }) sb.append(n).append("\n")
                }
                sb.append("\n# 기기: ").append(android.os.Build.MODEL).append(" / Android ").append(android.os.Build.VERSION.RELEASE)
                    .append(" / ").append(android.os.Build.DISPLAY).append("\n")
            } catch (e: Exception) {
                sb.append("목록 수집 실패: ").append(e.message)
            }
            return sb.toString()
        }

        private fun manifestSummary(pkg: String): String {
            val out = StringBuilder()
            val ctx = createPackageContext(pkg, 0)
            val xp = ctx.assets.openXmlResourceParser("AndroidManifest.xml")
            val ns = "http://schemas.android.com/apk/res/android"
            var comp = ""
            var depth = 0
            var ev = xp.eventType
            val perms = ArrayList<String>()
            while (ev != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                if (ev == org.xmlpull.v1.XmlPullParser.START_TAG) {
                    val t = xp.name
                    val name = xp.getAttributeValue(ns, "name") ?: ""
                    when (t) {
                        "uses-permission" -> perms.add(name.removePrefix("android.permission."))
                        "permission" -> out.append("권한 정의: ").append(name).append("\n")
                        "activity", "activity-alias", "service", "receiver", "provider" -> {
                            val ex = xp.getAttributeValue(ns, "exported") ?: "-"
                            val pm2 = xp.getAttributeValue(ns, "permission")
                            comp = t
                            out.append("[").append(t).append("] ").append(name).append(" exported=").append(ex)
                            if (pm2 != null) out.append(" permission=").append(pm2)
                            out.append("\n")
                        }
                        "action" -> if (comp.isNotEmpty()) out.append("    action: ").append(name).append("\n")
                        "category" -> {}
                        "data" -> if (comp.isNotEmpty()) out.append("    data: ")
                            .append(xp.getAttributeValue(ns, "scheme") ?: "").append(" ")
                            .append(xp.getAttributeValue(ns, "host") ?: "").append("\n")
                    }
                    depth++
                } else if (ev == org.xmlpull.v1.XmlPullParser.END_TAG) {
                    if (xp.name in listOf("activity", "activity-alias", "service", "receiver", "provider")) comp = ""
                    depth--
                }
                ev = xp.next()
            }
            xp.close()
            val r = out.toString()
            val head = "권한: " + perms.joinToString(", ") + "\n"
            return (head + r).take(12000)
        }

        @JavascriptInterface
        fun svcTest(pkg: String, action: String): String {
            return try {
                val i = Intent(action).setPackage(pkg)
                val ri = packageManager.queryIntentServices(i, 0)
                if (ri.isEmpty()) return "받는 서비스를 찾지 못함"
                val si = ri[0].serviceInfo
                i.setClassName(si.packageName, si.name)
                val cn = startService(i)
                if (cn != null) "보냄 → " + cn.shortClassName else "서비스가 시작되지 않음"
            } catch (e: Exception) {
                "실패: " + e.javaClass.simpleName + " " + (e.message ?: "")
            }
        }

        @JavascriptInterface
        fun mediaKey(code: Int): String {
            return try {
                val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
                am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
                "키 " + code + " 보냄"
            } catch (e: Exception) {
                "실패: " + e.javaClass.simpleName + " " + (e.message ?: "")
            }
        }

        @JavascriptInterface
        fun tsIntent(action: String): String {
            return try {
                val i = Intent(action).setClassName("com.tailscale.ipn", "com.tailscale.ipn.IPNReceiver")
                sendBroadcast(i)
                "방송 보냄: " + action.substringAfterLast('.')
            } catch (e: Exception) {
                "실패: " + e.javaClass.simpleName + " " + (e.message ?: "")
            }
        }

        @JavascriptInterface
        fun radioCtl(spec: String): String = this@MainActivity.radioCtl(spec)
        @JavascriptInterface
        fun contactSync(): String {
            btExec.execute { try { js("onNativeContacts", contactSyncRun()) } catch (e: Throwable) { js("onNativeContacts", JSONObject().put("err", e.message ?: "오류")) } }
            return "시작"
        }
        @JavascriptInterface
        fun netCheck(): String { Thread { val r = try { netCheckRun() } catch (e: Throwable) { "실패: " + e.message }; js("onNativeNetCheck", JSONObject().put("text", r)) }.start(); return "시작" }
        @JavascriptInterface
        fun httpGet(id: String, url: String): String {
            Thread {
                val o = try { httpGetPlain(url) } catch (e: Throwable) { JSONObject().put("err", e.javaClass.simpleName + " " + (e.message ?: "").take(80)) }
                js("onNativeHttp", o.put("id", id))
            }.start()
            return "시작"
        }
        @JavascriptInterface
        fun setDialPending(on: Boolean) { dialPending = on }
        @JavascriptInterface
        fun callLogSync(): String { btExec.execute { try { callLogSyncRun() } catch (e: Throwable) {} }; return "시작" }
        @JavascriptInterface
        fun btDump(): String = synchronized(btLast) { "허브=" + btHubOk + " 상태=" + btState + " 번호=" + btNumber + "\n" + btLast.entries.joinToString("\n") { it.key.toString() + ": " + it.value.take(120) } }
        @JavascriptInterface
        fun screen(on: Boolean): String = this@MainActivity.radioCtl("@0/18:" + (if (on) 0 else 1))
        @JavascriptInterface
        fun volume(dir: String): String {
            return try {
                val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                val st = android.media.AudioManager.STREAM_MUSIC
                val max = am.getStreamMaxVolume(st)
                when {
                    dir == "up" -> am.adjustStreamVolume(st, android.media.AudioManager.ADJUST_RAISE, android.media.AudioManager.FLAG_SHOW_UI)
                    dir == "down" -> am.adjustStreamVolume(st, android.media.AudioManager.ADJUST_LOWER, android.media.AudioManager.FLAG_SHOW_UI)
                    dir == "mute" -> am.adjustStreamVolume(st, android.media.AudioManager.ADJUST_MUTE, android.media.AudioManager.FLAG_SHOW_UI)
                    dir == "unmute" -> am.adjustStreamVolume(st, android.media.AudioManager.ADJUST_UNMUTE, android.media.AudioManager.FLAG_SHOW_UI)
                    dir.startsWith("set:") -> am.setStreamVolume(st, (dir.substring(4).toInt().coerceIn(0, 100) * max / 100), android.media.AudioManager.FLAG_SHOW_UI)
                }
                "볼륨 " + am.getStreamVolume(st) + "/" + max
            } catch (e: Throwable) { "실패: " + (e.message ?: e.javaClass.simpleName) }
        }

        @JavascriptInterface
        fun radioBg(): String {
            return try {
                val i = Intent("com.syu.radio.msgservice").setClassName("com.syu.radio", "com.syu.radio.broadcast.MyService").putExtra("data", "on")
                val cn = startService(i)
                if (cn != null) "보냄: 라디오 화면 없이 시작" else "서비스가 시작되지 않음"
            } catch (e: Exception) {
                "실패: " + e.javaClass.simpleName + " " + (e.message ?: "")
            }
        }

        @JavascriptInterface
        fun apkUpload(pkgs: String, token: String, repo: String): Boolean {
            if (token.isEmpty() || repo.isEmpty()) return false
            Thread {
                val list = if (pkgs == "@syu") {
                    packageManager.getInstalledPackages(0).map { it.packageName }
                        .filter { it.startsWith("com.syu.") || it.startsWith("com.fyt.") || it == "net.easyconn" }.sorted()
                } else pkgs.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                val res = JSONArray()
                for ((n, pkg) in list.withIndex()) {
                    val r = JSONObject().put("pkg", pkg)
                    try {
                        js("onNativeApkProg", JSONObject().put("i", n + 1).put("n", list.size).put("pkg", pkg).put("msg", "올리는 중"))
                        val ai = packageManager.getApplicationInfo(pkg, 0)
                        val files = ArrayList<String>()
                        files.add(ai.sourceDir)
                        ai.splitSourceDirs?.let { files.addAll(it) }
                        val out = JSONArray()
                        for ((idx, path) in files.withIndex()) {
                            val f = File(path)
                            val name = if (idx == 0) "$pkg.apk" else "$pkg.split$idx.apk"
                            if (f.length() > 70L * 1024 * 1024) { out.put(name + " 너무 큼 " + f.length() / 1048576 + "MB"); continue }
                            out.put(name + " " + (f.length() / 1024) + "KB " + ghPutFile(repo, token, "apks/$name", "apk $name", f))
                        }
                        r.put("r", out)
                    } catch (e: Throwable) {
                        r.put("r", JSONArray().put("실패: " + e.javaClass.simpleName + " " + (e.message ?: "")))
                    }
                    res.put(r)
                }
                js("onNativeApkUp", JSONObject().put("list", res))
            }.start()
            return true
        }

        @JavascriptInterface
        fun featureCheck(token: String, repo: String): Boolean {
            if (token.isEmpty() || repo.isEmpty()) return false
            Thread {
                val sb = StringBuilder()
                try {
                    sb.append("# 올인원 기능 점검\n")
                    sb.append("기기: ").append(android.os.Build.MODEL).append(" / Android ").append(android.os.Build.VERSION.RELEASE)
                        .append(" / ").append(android.os.Build.DISPLAY).append("\nABI: ").append(android.os.Build.SUPPORTED_ABIS.joinToString(",")).append("\n")
                    sb.append("앱 버전: ").append(try { packageManager.getPackageInfo(packageName, 0).versionName } catch (e: Exception) { "?" }).append("\n\n")
                    val pm = packageManager
                    val syu = pm.getInstalledPackages(0).filter { it.packageName.startsWith("com.syu.") || it.packageName.startsWith("com.fyt.") }.sortedBy { it.packageName }
                    sb.append("## 시스템 앱 (").append(syu.size).append("개)\n")
                    for (pi in syu) {
                        val dir = pi.applicationInfo?.sourceDir ?: ""
                        sb.append(pi.packageName).append(" v").append(pi.versionName).append(" ").append(File(dir).length() / 1024).append("KB ").append(dir).append("\n")
                    }
                    sb.append("\n## 시스템 서비스(com.syu.ms) 모듈 연결 (0~30번)\n")
                    for (code in 0..30) {
                        val b = radioModule(code)
                        val d = try { b?.interfaceDescriptor } catch (e: Throwable) { "?" }
                        sb.append(code).append(": ").append(if (b == null) "없음" else "있음 " + d).append("\n")
                    }
                    sb.append("\n## ModuleService 액션별 연결\n")
                    for (act in listOf("main", "radio", "bt", "dvd", "sound", "ipod", "tv", "canbus", "tpms", "dvr", "steer", "customer", "obd", "amp")) {
                        val latch = java.util.concurrent.CountDownLatch(1)
                        var info = "연결 안 됨"
                        val conn = object : android.content.ServiceConnection {
                            override fun onServiceConnected(n: android.content.ComponentName?, b: android.os.IBinder?) {
                                info = try { "연결됨 " + b?.interfaceDescriptor } catch (e: Throwable) { "연결됨" }
                                latch.countDown()
                            }
                            override fun onServiceDisconnected(n: android.content.ComponentName?) {}
                        }
                        val ok = try { bindService(Intent("com.syu.ms.$act").setPackage("com.syu.ms"), conn, Context.BIND_AUTO_CREATE) } catch (e: Throwable) { false }
                        if (ok) latch.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS) else info = "bind 거부"
                        sb.append(act).append(": ").append(info).append("\n")
                        try { unbindService(conn) } catch (e: Throwable) {}
                    }
                    sb.append("\n## 앱별 외부 명령·서비스(매니페스트)\n")
                    val keys = listOf("com.syu.bt", "com.syu.canbus", "com.syu.eq", "com.syu.steer", "com.syu.settings", "com.syu.av", "com.syu.tv", "com.syu.carlink",
                        "com.syu.onekeynavi", "com.syu.video", "com.syu.carui", "com.syu.carmark", "com.syu.doublecamera", "com.syu.frontvideo", "com.syu.fytgesture",
                        "com.fyt.screenbutton", "com.syu.ps", "com.syu.ss", "com.syu.us", "com.syu.cs", "com.syu.sha", "com.syu.market")
                    for (pkg in keys) {
                        try {
                            pm.getPackageInfo(pkg, 0)
                            sb.append("\n### ").append(pkg).append("\n").append(manifestSummary(pkg).take(3500)).append("\n")
                        } catch (e: Exception) {}
                    }
                } catch (e: Throwable) {
                    sb.append("\n점검 중 오류: ").append(e.javaClass.simpleName).append(" ").append(e.message)
                }
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmm", java.util.Locale.US).format(java.util.Date())
                val path = "reports/feature-$stamp.txt"
                val tmp = File(cacheDir, "feature.txt")
                tmp.writeText(sb.toString())
                val res = ghPutFile(repo, token, path, "기능 점검 $stamp", tmp)
                js("onNativeFeature", JSONObject().put("ok", res == "올림").put("msg", path + " (" + tmp.length() / 1024 + "KB) " + res))
            }.start()
            return true
        }

        @JavascriptInterface
        fun pairStart(code: String): String =
            if (Regex("\\d{4,8}").matches(code)) this@MainActivity.pairStart(code) else ""

        @JavascriptInterface
        fun pairStop() {
            this@MainActivity.pairStop()
        }

        @JavascriptInterface
        fun copyText(text: String): Boolean {
            return try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("carAssistant", text))
                true
            } catch (e: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun shareText(text: String): Boolean {
            return try {
                val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                val c = Intent.createChooser(i, "앱 목록 보내기")
                c.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(c)
                true
            } catch (e: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun saveText(name: String, text: String): String {
            return try {
                val dir = getExternalFilesDir(null) ?: filesDir
                val f = File(dir, name)
                f.writeText(text)
                f.absolutePath
            } catch (e: Exception) {
                ""
            }
        }

        /** 브라우저로 주소를 연다. 보안을 위해 https 주소만 허용한다. */
        @JavascriptInterface
        fun openUrl(pkg: String, url: String): Boolean {
            if (!url.startsWith("https://") || url.length > 600) return false
            return try {
                val i = Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (pkg.isNotEmpty() && packageManager.getLaunchIntentForPackage(pkg) != null) i.setPackage(pkg)
                startActivity(i)
                true
            } catch (e: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun launchApp(pkg: String): Boolean {
            return try {
                val i = packageManager.getLaunchIntentForPackage(pkg) ?: return false
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(i)
                true
            } catch (e: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun inputDevices(): String {
            val arr = JSONArray()
            try {
                for (id in InputDevice.getDeviceIds()) {
                    val d = InputDevice.getDevice(id) ?: continue
                    val src = d.sources
                    val kind = when {
                        src and InputDevice.SOURCE_KEYBOARD == InputDevice.SOURCE_KEYBOARD -> "키"
                        src and InputDevice.SOURCE_DPAD == InputDevice.SOURCE_DPAD -> "방향키"
                        src and InputDevice.SOURCE_TOUCHSCREEN == InputDevice.SOURCE_TOUCHSCREEN -> "터치"
                        else -> "기타"
                    }
                    arr.put(JSONObject().put("id", id).put("n", d.name).put("k", kind))
                }
            } catch (e: Exception) {
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun setKeyProbe(on: Boolean) {
            main.post { this@MainActivity.setKeyProbe(on) }
        }

        @JavascriptInterface
        fun setFullscreen(on: Boolean) {
            getSharedPreferences("ui", MODE_PRIVATE).edit().putBoolean("full", on).apply()
            main.post { applyFullscreen() }
        }

        @JavascriptInterface
        fun getFullscreen(): Boolean = fullscreenOn()

        @JavascriptInterface
        fun setAudio(duck: Int, resume: Boolean) {
            getSharedPreferences("audio", MODE_PRIVATE).edit()
                .putInt("duck", duck).putBoolean("resume", resume).apply()
        }

        @JavascriptInterface
        fun getAudio(): String {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val o = JSONObject().put("duck", audioDuck()).put("resume", audioResume())
            try {
                o.put("vol", am.getStreamVolume(AudioManager.STREAM_MUSIC))
                o.put("max", am.getStreamMaxVolume(AudioManager.STREAM_MUSIC))
                o.put("active", am.isMusicActive)
            } catch (e: Exception) {
            }
            return o.toString()
        }

        @JavascriptInterface
        fun setApiKey(k: String): Boolean {
            val t = k.trim()
            if (!t.startsWith("sk-or-") || t.length < 20) return false
            getSharedPreferences("ai", MODE_PRIVATE).edit().putString("key", t).apply()
            return true
        }

        @JavascriptInterface
        fun clearApiKey() {
            getSharedPreferences("ai", MODE_PRIVATE).edit().remove("key").apply()
        }

        @JavascriptInterface
        fun hasApiKey(): Boolean = if (aiProv() == "hermes") useHermes() else aiKey().isNotEmpty()

        @JavascriptInterface
        fun keyTail(): String = (if (aiProv() == "hermes") hKey() else aiKey()).takeLast(4)

        @JavascriptInterface
        fun aiInfo(): String = JSONObject().put("prov", aiProv())
            .put("orKey", aiKey().isNotEmpty()).put("orTail", aiKey().takeLast(4))
            .put("hUrl", hUrl()).put("hKey", hKey().isNotEmpty()).put("hTail", hKey().takeLast(4)).toString()

        @JavascriptInterface
        fun setAiProv(p: String) {
            aiPrefs().edit().putString("prov", if (p == "hermes") "hermes" else "or").apply()
        }

        // 주소와 키 저장. 키가 비어 있으면 기존 키를 유지한다. 성공하면 빈 문자열, 실패하면 이유를 돌려준다
        @JavascriptInterface
        fun setHermes(url: String, key: String): String {
            val u = url.trim()
            val err = hermesUrlError(u)
            if (err.isNotEmpty()) return err
            val k = key.trim()
            if (k.isEmpty() && hKey().isEmpty()) return "API 키를 입력해 주세요"
            if (k.isNotEmpty() && (k.length < 16 || k.contains(" "))) return "키 형식이 올바르지 않습니다"
            val e = aiPrefs().edit().putString("hurl", u).putString("prov", "hermes")
            if (k.isNotEmpty()) e.putString("hkey", k)
            e.apply()
            hSid = ""
            return ""
        }

        @JavascriptInterface
        fun clearHermes() {
            aiPrefs().edit().remove("hkey").putString("prov", "or").apply()
        }

        @JavascriptInterface
        fun testHermes() {
            if (destroyed) return
            aiExec.execute { hermesTest() }
        }

        @JavascriptInterface
        fun ask(modelsJson: String, messagesJson: String) {
            if (destroyed) return
            aiExec.execute {
                try {
                    askAi(modelsJson, messagesJson)
                } catch (e: Exception) {
                    aiEmit(false, "", "", "오류: ${e.message}")
                }
            }
        }

        @JavascriptInterface
        fun diag(): String {
            val o = JSONObject()
            o.put("model", Build.MODEL)
            o.put("release", Build.VERSION.RELEASE)
            o.put("sdk", Build.VERSION.SDK_INT)
            o.put("versionCode", installedVersionCode())
            o.put("uiBuild", curUi)
            o.put("uiSource", uiSource)
            o.put("updState", updState)
            o.put("canInstall", packageManager.canRequestPackageInstalls())
            o.put("overlay", try { Settings.canDrawOverlays(this@MainActivity) } catch (e: Exception) { false })
            o.put("root", suPath() != null)
            o.put("updLastOk", updPrefs().getLong("lastOkAt", 0L))
            o.put("aiKey", aiKey().isNotEmpty())
            o.put("aiProv", aiProv()).put("hermes", useHermes())
            try {
                val ba = BluetoothAdapter.getDefaultAdapter()
                o.put("btHas", ba != null)
                o.put("btOn", ba?.isEnabled ?: false)
                val names = JSONArray()
                ba?.bondedDevices?.forEach { names.put(it.name ?: it.address) }
                o.put("btBonded", names)
            } catch (e: Exception) {
                o.put("btHas", false)
                o.put("btErr", e.javaClass.simpleName)
            }
            o.put("fine", granted(Manifest.permission.ACCESS_FINE_LOCATION))
            o.put("coarse", granted(Manifest.permission.ACCESS_COARSE_LOCATION))
            o.put("mic", granted(Manifest.permission.RECORD_AUDIO))
            try {
                val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
                val all = lm.allProviders
                o.put("gpsProvider", all.contains(LocationManager.GPS_PROVIDER))
                o.put(
                    "gpsOn",
                    all.contains(LocationManager.GPS_PROVIDER) &&
                        lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
                )
                o.put("netProvider", all.contains(LocationManager.NETWORK_PROVIDER))
                o.put(
                    "netOn",
                    all.contains(LocationManager.NETWORK_PROVIDER) &&
                        lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
                )
            } catch (e: Exception) {
                o.put("gpsProvider", false)
                o.put("gpsOn", false)
                o.put("netProvider", false)
                o.put("netOn", false)
            }
            o.put(
                "speech",
                try {
                    SpeechRecognizer.isRecognitionAvailable(this@MainActivity)
                } catch (e: Exception) {
                    false
                }
            )
            o.put("ttsReady", ttsReady)
            o.put("ttsKo", ttsKo)
            o.put(
                "ttsEngines",
                try {
                    tts?.engines?.size ?: 0
                } catch (e: Exception) {
                    0
                }
            )
            val l = lastLoc
            if (l != null) {
                val j = locJson(l)
                j.put("ageSec", (System.currentTimeMillis() - lastLocAt) / 1000)
                o.put("loc", j)
            }
            return o.toString()
        }
    }
}

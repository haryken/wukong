package com.ubtrobot.mini.speech.framework.demo.selfcontrol

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.ubtrobot.mini.speech.framework.demo.AppApkUpdater
import com.ubtrobot.mini.speech.framework.demo.DemoSpeech
import com.ubtrobot.mini.speech.framework.demo.WakeEngineSettings
import com.ubtrobot.mini.speech.framework.demo.XiaozhiDns
import com.ubtrobot.mini.speech.framework.demo.directai.AiBackendSettings
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.Charset
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * HTTP Self-Control LAN :8080 — GET /, GET/POST /api/config (Otto parity).
 */
object SelfControlHttpServer {
    private const val TAG = "SelfControlHttp"
    const val PORT = 8080
    /** Cap POST body JSON (bytes). Self-Control JSON is small; avoid OOM on bad clients. */
    private const val MAX_POST_BODY_BYTES = 1_048_576
    /** Cap APK upload (bytes) — khớp AppApkUpdater.MAX_APK_BYTES. */
    private const val MAX_APK_UPLOAD_BYTES = AppApkUpdater.MAX_APK_BYTES

    @Volatile private var serverSocket: ServerSocket? = null
    private val running = AtomicBoolean(false)
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var onIdentityChanged: (() -> Unit)? = null
    @Volatile private var onAiBackendChanged: (() -> Unit)? = null
    @Volatile private var appContext: Context? = null
    private val identityApplyLock = Any()
    @Volatile private var identityApplyScheduled = false
    /** POST mới trong lúc đang apply → chạy lại 1 lần với config mới nhất. */
    @Volatile private var identityApplyPending = false

    fun setOnIdentityChanged(cb: (() -> Unit)?) {
        onIdentityChanged = cb
    }

    fun setOnAiBackendChanged(cb: (() -> Unit)?) {
        onAiBackendChanged = cb
    }

    private fun scheduleAiBackendChanged() {
        pool.execute {
            try {
                onAiBackendChanged?.invoke()
            } catch (e: Exception) {
                Log.e(TAG, "onAiBackendChanged: ${e.message}", e)
            }
        }
    }

    /** Prefs đã ghi — đánh thức process speech (HTTP có thể đang ở process UI). */
    private fun wakeSpeechBackendApply() {
        AiBackendSettings.notifySpeechProcess(appContext)
        val run = Runnable {
            try {
                DemoSpeech.applyAiBackendFromSelfControl()
            } catch (e: Exception) {
                Log.e(TAG, "wakeSpeechBackendApply: ${e.message}", e)
            }
        }
        Handler(Looper.getMainLooper()).post(run)
    }

    /** Defer ApplyDeviceIdentity so HTTP can finish first; coalesce rapid POSTs. */
    private fun scheduleIdentityChanged() {
        synchronized(identityApplyLock) {
            if (identityApplyScheduled) {
                identityApplyPending = true
                Log.i(TAG, "identity apply in flight – mark pending for latest config")
                return
            }
            identityApplyScheduled = true
            identityApplyPending = false
        }
        pool.execute {
            try {
                while (true) {
                    try {
                        Thread.sleep(800)
                        onIdentityChanged?.invoke()
                    } catch (e: Exception) {
                        Log.w(TAG, "onIdentityChanged: ${e.message}")
                    }
                    val again = synchronized(identityApplyLock) {
                        if (identityApplyPending) {
                            identityApplyPending = false
                            true
                        } else {
                            identityApplyScheduled = false
                            false
                        }
                    }
                    if (!again) break
                    Log.i(TAG, "identity apply pending – run again with latest config")
                }
            } catch (e: Exception) {
                Log.w(TAG, "scheduleIdentityChanged: ${e.message}")
                synchronized(identityApplyLock) {
                    identityApplyScheduled = false
                    identityApplyPending = false
                }
            }
        }
    }

    /** Tên process hiện tại (vd. package hoặc package:speech). */
    private fun currentProcessName(context: Context): String {
        return try {
            java.io.File("/proc/self/cmdline").readText().trim('\u0000', ' ', '\n')
                .ifBlank { context.packageName }
        } catch (_: Exception) {
            context.packageName
        }
    }

    /**
     * Bind :8080 trên process sống lâu (:speech) — process chính thường bị ROM kill
     * → mất HTTP → UI "Failed to fetch". Nếu process khác đã bind thì bỏ qua (EADDRINUSE).
     */
    fun start(context: Context) {
        SelfControlStore.init(context)
        IdleNudgeSettings.init(context)
        WakeEngineSettings.init(context)
        AppApkUpdater.init(context)
        appContext = context.applicationContext
        SelfControlCameraMjpeg.init(context)
        SelfControlIntercom.init(context)
        SelfControlTunnelBridge.init(context)
        SelfControlQuickShare.init(context)
        SelfControlGameSpeak.init(context)
        try {
            SystemSoundSettings.init(context)
        } catch (_: Exception) {
        }
        try {
            RobotLogBuffer.start()
        } catch (_: Exception) {
        }
        if (SelfControlStore.getTunnelRelayUrl().isNotEmpty()) {
            SelfControlTunnelBridge.start()
        }
        if (!running.compareAndSet(false, true)) {
            Log.i(TAG, "already running on :$PORT (in-process)")
            return
        }
        val proc = currentProcessName(context)
        pool.execute {
            try {
                // Nếu là process :speech mới, tự dọn process :speech mồ côi cũ hơn (nếu có)
                // để giải phóng cổng :8080 và thiết bị mic ALSA (tránh treo snd_pcm_open + ANR).
                if (proc.endsWith(":speech")) {
                    if (killStaleSpeechProcesses(context) > 0) {
                        try { Thread.sleep(300) } catch (_: InterruptedException) {}
                    }
                }
                val ss = ServerSocket(PORT)
                serverSocket = ss
                Log.i(TAG, "Self-Control HTTP listening 0.0.0.0:$PORT proc=$proc url=${configUrl()}")
                while (running.get()) {
                    try {
                        val sock = ss.accept()
                        pool.execute { handleClient(sock) }
                    } catch (e: Exception) {
                        if (running.get()) Log.w(TAG, "accept: ${e.message}")
                    }
                }
            } catch (e: java.net.BindException) {
                // Process kia đang giữ :8080 — OK, không coi là lỗi chết server.
                Log.i(TAG, "bind :$PORT EADDRINUSE (process khác đang serve) proc=$proc")
                running.set(false)
            } catch (e: Exception) {
                Log.e(TAG, "bind :$PORT failed proc=$proc: ${e.message}", e)
                running.set(false)
            }
        }
    }

    /**
     * Gọi sớm nhất trong SpeechApplication.onCreate() — nếu process hiện tại là `:speech`,
     * dọn sạch mọi process `:speech` mồ côi cũ hơn trước khi MicrophoneArrayService gọi snd_pcm_open.
     */
    @JvmStatic
    fun cleanupStaleSpeechIfNeeded(context: Context) {
        val proc = currentProcessName(context)
        if (!proc.endsWith(":speech")) return
        if (killStaleSpeechProcesses(context) > 0) {
            try { Thread.sleep(250) } catch (_: InterruptedException) {}
        }
    }

    /**
     * Dọn các process `:speech` mồ côi cũ (rơi khỏi ActivityManagerService sau force-stop/update)
     * đang ôm cổng :8080 và thiết bị mic ALSA. Chỉ giết PID khác cùng UID có cmdline = `<pkg>:speech`.
     */
    private fun killStaleSpeechProcesses(context: Context): Int {
        val myPid = android.os.Process.myPid()
        val targetCmd = "${context.packageName}:speech"
        var killed = 0
        try {
            val procDir = java.io.File("/proc")
            val entries = procDir.listFiles() ?: return 0
            for (entry in entries) {
                val pid = entry.name.toIntOrNull() ?: continue
                if (pid == myPid) continue
                val cmdFile = java.io.File(entry, "cmdline")
                val cmd = try {
                    cmdFile.readText(Charsets.US_ASCII).trim('\u0000', ' ', '\n', '\r')
                } catch (_: Throwable) {
                    continue
                }
                if (cmd == targetCmd) {
                    Log.w(TAG, "Dọn process :speech mồ côi cũ pid=$pid (myPid=$myPid)")
                    try {
                        android.os.Process.killProcess(pid)
                        killed++
                    } catch (_: Throwable) {
                    }
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "killStaleSpeechProcesses: ${t.message}")
        }
        return killed
    }

    fun stop() {
        running.set(false)
        SelfControlTunnelBridge.stop()
        SelfControlQuickShare.stop()
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
    }

    fun configUrl(): String {
        val ip = lanIpv4() ?: "127.0.0.1"
        return "http://$ip:$PORT"
    }

    fun lanIpv4(): String? {
        try {
            for (nif in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name?.lowercase() ?: ""
                for (addr in Collections.list(nif.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val host = addr.hostAddress ?: continue
                        if (name.contains("wlan") || name.contains("wifi") || name.contains("ap")) {
                            return host
                        }
                    }
                }
            }
            for (nif in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in Collections.list(nif.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress
                    }
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    private fun handleClient(sock: Socket) {
        try {
            sock.soTimeout = 15_000
            val rawIn = sock.getInputStream()
            val headersText = readHttpHeaders(rawIn) ?: return
            val headerLines = headersText.split("\r\n")
            if (headerLines.isEmpty()) return
            val parts = headerLines[0].split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val pathAndQuery = parts[1]
            val path = pathAndQuery.substringBefore('?')
            val query = pathAndQuery.substringAfter('?', "")
            var contentLength = 0L
            var upgrade = ""
            var wsKey = ""
            for (i in 1 until headerLines.size) {
                val line = headerLines[i]
                if (line.isEmpty()) continue
                val lower = line.lowercase()
                if (lower.startsWith("content-length:")) {
                    contentLength = lower.substringAfter(':').trim().toLongOrNull() ?: 0L
                } else if (lower.startsWith("upgrade:")) {
                    upgrade = lower.substringAfter(':').trim()
                } else if (lower.startsWith("sec-websocket-key:")) {
                    wsKey = line.substringAfter(':').trim()
                }
            }

            // WebSocket intercom (đàm thoại 2 chiều)
            if (upgrade.contains("websocket") && wsKey.isNotEmpty() &&
                (path == "/ws/intercom" || path == "/intercom")
            ) {
                sock.soTimeout = 0
                SelfControlIntercom.handleWebSocket(sock, wsKey)
                return
            }

            // MJPEG realtime — giữ socket lâu
            if (method == "GET" && (path == "/cam/mjpeg" || path == "/video")) {
                sock.soTimeout = 0
                SelfControlCameraMjpeg.writeMjpeg(sock)
                return
            }
            if (method == "GET" && (path == "/cam/snapshot.jpg" || path == "/cam/snapshot")) {
                SelfControlCameraMjpeg.writeSnapshotResponse(sock.getOutputStream())
                return
            }

            // Upload APK (binary) — stream thẳng xuống file (tránh OOM khi APK > 100 MB)
            if (method == "POST" && path == "/api/app_update/upload") {
                sock.soTimeout = 10 * 60_000
                if (contentLength <= 0L || contentLength > MAX_APK_UPLOAD_BYTES) {
                    writeResponse(
                        sock.getOutputStream(), 400, "application/json; charset=utf-8",
                        """{"success":false,"error":"APK size invalid (1 byte … ${MAX_APK_UPLOAD_BYTES / 1024 / 1024} MB)"}"""
                    )
                    return
                }
                val fileName = queryParam(query, "name") ?: "upload.apk"
                val resp = AppApkUpdater.startUploadInstallFromStream(rawIn, contentLength, fileName)
                writeResponse(
                    sock.getOutputStream(),
                    if (resp.optBoolean("success") || resp.optBoolean("started")) 200 else 400,
                    "application/json; charset=utf-8",
                    resp.toString()
                )
                return
            }

            val body = if (contentLength > 0) {
                if (contentLength > MAX_POST_BODY_BYTES) {
                    writeResponse(
                        sock.getOutputStream(),
                        400,
                        "application/json; charset=utf-8",
                        """{"success":false,"error":"body too large"}"""
                    )
                    return
                }
                String(readExact(rawIn, contentLength.toInt()), Charsets.UTF_8)
            } else ""

            when {
                method == "OPTIONS" -> writeResponse(sock.getOutputStream(), 204, "text/plain", "")
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    val html = loadHtml()
                    writeResponse(sock.getOutputStream(), 200, "text/html; charset=utf-8", html)
                }
                // User lỡ dán API key lên thanh địa chỉ → /sk-proj-… — đưa về trang chính + cảnh báo.
                method == "GET" && looksLikePastedApiKeyPath(path) -> {
                    Log.w(TAG, "GET path giống API key — redirect /?pasted_key=1")
                    writeRedirect(sock.getOutputStream(), "/?pasted_key=1")
                }
                method == "GET" && path == "/self_control.css" -> {
                    writeAsset(sock, "self_control.css", "text/css; charset=utf-8")
                }
                method == "GET" && path == "/wireos_ai.css" -> {
                    writeAsset(sock, "wireos_ai.css", "text/css; charset=utf-8")
                }
                method == "GET" && path == "/wireos_style.css" -> {
                    writeAsset(sock, "wireos_style.css", "text/css; charset=utf-8")
                }
                method == "GET" && path == "/wireos_wing.css" -> {
                    writeAsset(sock, "wireos_wing.css", "text/css; charset=utf-8")
                }
                method == "GET" && path == "/self_control_i18n.js" -> {
                    writeAsset(sock, "self_control_i18n.js", "application/javascript; charset=utf-8")
                }
                method == "GET" && path == "/mini-brand.png" -> {
                    writeAsset(sock, "mini-brand.png", "image/png")
                }
                method == "GET" && path == "/favicon.ico" -> {
                    writeAsset(sock, "mini-brand.png", "image/png")
                }
                method == "GET" && path == "/vector-logo.png" -> {
                    writeAsset(sock, "vector-logo.png", "image/png")
                }
                method == "GET" && path == "/vector-logo.svg" -> {
                    writeAsset(sock, "vector-logo.svg", "image/svg+xml")
                }
                method == "GET" && path == "/fonts/DroidSans.woff" -> {
                    writeAsset(sock, "fonts/DroidSans.woff", "font/woff")
                }
                method == "GET" && path == "/fonts/h1Font.ttf" -> {
                    writeAsset(sock, "fonts/h1Font.ttf", "font/ttf")
                }
                method == "GET" && path == "/fonts/fa-solid-900.woff2" -> {
                    writeAsset(sock, "fonts/fa-solid-900.woff2", "font/woff2")
                }
                method == "GET" && path == "/games" -> {
                    writeResponse(
                        sock.getOutputStream(), 200, "text/html; charset=utf-8",
                        """<meta http-equiv="refresh" content="0;url=/games/">"""
                    )
                }
                method == "GET" && path.startsWith("/games/") -> {
                    val rel = path.removePrefix("/").let { if (it.endsWith("/")) it + "index.html" else it }
                    if (rel.contains("..")) {
                        writeResponse(sock.getOutputStream(), 404, "text/plain", "Not Found")
                    } else {
                        writeAsset(sock, rel, assetContentType(rel))
                    }
                }
                method == "POST" && path == "/api/game_speak" -> {
                    val req = try {
                        JSONObject(body.ifBlank { "{}" })
                    } catch (_: Exception) {
                        JSONObject()
                    }
                    val resp = SelfControlGameSpeak.speak(req.optString("text"), req.optString("lang"))
                    writeResponse(
                        sock.getOutputStream(),
                        if (resp.optBoolean("success")) 200 else 400,
                        "application/json; charset=utf-8",
                        resp.toString()
                    )
                }
                method == "POST" && path == "/api/game_context" -> {
                    val req = try {
                        JSONObject(body.ifBlank { "{}" })
                    } catch (_: Exception) {
                        JSONObject()
                    }
                    SelfControlGameContext.update(
                        req.optString("game"),
                        req.optString("exitId"),
                        req.optString("summary")
                    )
                    writeResponse(sock.getOutputStream(), 200, "application/json; charset=utf-8", """{"success":true}""")
                }
                method == "GET" && path == "/api/ai_backend" -> {
                    val out = try {
                        appContext?.let { AiBackendSettings.init(it) }
                        AiBackendSettings.statusJson()
                    } catch (e: Exception) {
                        JSONObject()
                            .put("success", false)
                            .put("error", e.message ?: "lỗi đọc AI")
                            .put("backend", "xiaozhi")
                            .put("label", "Xiaozhi")
                            .put("config", JSONObject())
                    }
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        out.toString()
                    )
                }
                method == "POST" && path == "/api/ai_backend" -> {
                    val resp = try {
                        val ctx = appContext
                        if (ctx == null) {
                            JSONObject().put("success", false).put("error", "appContext null — chưa init HTTP")
                        } else {
                            AiBackendSettings.init(ctx)
                            val req = JSONObject(body.ifBlank { "{}" })
                            Log.i(TAG, "POST /api/ai_backend backend=${req.optString("backend")} bodyLen=${body.length}")
                            AiBackendSettings.applyPatch(req)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "POST /api/ai_backend: ${e.message}", e)
                        JSONObject().put("success", false).put("error", e.message ?: "lỗi")
                    }
                    if (resp.optBoolean("success", true) && !resp.has("error")) {
                        resp.put("applied", true)
                        if (!resp.has("session")) {
                            resp.put("session", resp.optString("label"))
                        }
                        if (resp.optBoolean("has_key", true)) {
                            resp.put("hint", "Đã gửi “xin chào” — chờ robot chào rồi nói.")
                        }
                        writeResponse(
                            sock.getOutputStream(),
                            200,
                            "application/json; charset=utf-8",
                            resp.toString()
                        )
                        wakeSpeechBackendApply()
                        return
                    }
                    writeResponse(
                        sock.getOutputStream(),
                        if (resp.optBoolean("success", true) && !resp.has("error")) 200 else 400,
                        "application/json; charset=utf-8",
                        resp.toString()
                    )
                }
                method == "GET" && path == "/api/wake_engine" -> {
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        WakeEngineSettings.statusJson().toString()
                    )
                }
                method == "GET" && path == "/api/wake_debug.wav" -> {
                    val wav = WakeEngineSettings.recentPcmWav()
                    if (wav == null) {
                        writeResponse(sock.getOutputStream(), 404, "text/plain", "Engine hiện tại không phải Sherpa")
                    } else {
                        val headers = buildString {
                            append("HTTP/1.1 200 OK\r\n")
                            append("Content-Type: audio/wav\r\n")
                            append("Content-Length: ${wav.size}\r\n")
                            append("Cache-Control: no-cache\r\n")
                            append("Access-Control-Allow-Origin: *\r\n")
                            append("Connection: close\r\n")
                            append("\r\n")
                        }.toByteArray(Charsets.US_ASCII)
                        val out = sock.getOutputStream()
                        out.write(headers)
                        out.write(wav)
                        out.flush()
                    }
                }
                method == "POST" && path == "/api/wake_engine" -> {
                    val resp = try {
                        WakeEngineSettings.applyPostJson(JSONObject(body.ifBlank { "{}" }))
                    } catch (e: Exception) {
                        JSONObject().put("success", false).put("error", e.message ?: "lỗi")
                    }
                    writeResponse(
                        sock.getOutputStream(),
                        if (resp.optBoolean("success")) 200 else 400,
                        "application/json; charset=utf-8",
                        resp.toString()
                    )
                }
                method == "GET" && path == "/api/system_sound" -> {
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        SystemSoundSettings.statusJson().toString()
                    )
                }
                method == "POST" && path == "/api/system_sound" -> {
                    val resp = try {
                        SystemSoundSettings.applyPostJson(JSONObject(body.ifBlank { "{}" }))
                    } catch (e: Exception) {
                        JSONObject().put("success", false).put("error", e.message ?: "lỗi")
                    }
                    writeResponse(
                        sock.getOutputStream(),
                        if (resp.optBoolean("success")) 200 else 400,
                        "application/json; charset=utf-8",
                        resp.toString()
                    )
                }
                method == "GET" && path == "/api/idle_nudge" -> {
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        IdleNudgeSettings.statusJson().toString()
                    )
                }
                method == "POST" && path == "/api/idle_nudge" -> {
                    val resp = try {
                        IdleNudgeSettings.applyPostJson(JSONObject(body.ifBlank { "{}" }))
                    } catch (e: Exception) {
                        JSONObject().put("success", false).put("error", e.message ?: "lỗi")
                    }
                    writeResponse(
                        sock.getOutputStream(),
                        if (resp.optBoolean("success")) 200 else 400,
                        "application/json; charset=utf-8",
                        resp.toString()
                    )
                }
                method == "GET" && path == "/api/logs" -> {
                    val after = queryParam(query, "after")?.toLongOrNull() ?: 0L
                    val n = queryParam(query, "n")?.toIntOrNull() ?: 250
                    val q = queryParam(query, "q") ?: ""
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        RobotLogBuffer.snapshotJson(after, n, q).toString()
                    )
                }
                method == "POST" && path == "/api/logs/clear" -> {
                    RobotLogBuffer.clear()
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        """{"success":true}"""
                    )
                }
                method == "GET" && path == "/api/face_greet" -> {
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        FaceGreetSettings.statusJson().toString()
                    )
                }
                method == "POST" && path == "/api/face_greet" -> {
                    val resp = try {
                        FaceGreetSettings.applyPostJson(JSONObject(body.ifBlank { "{}" }))
                    } catch (e: Exception) {
                        JSONObject().put("success", false).put("error", e.message ?: "lỗi")
                    }
                    writeResponse(
                        sock.getOutputStream(),
                        if (resp.optBoolean("success")) 200 else 400,
                        "application/json; charset=utf-8",
                        resp.toString()
                    )
                }
                method == "GET" && path == "/api/xiaozhi_dns" -> {
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        XiaozhiDns.statusJson().toString()
                    )
                }
                method == "POST" && path == "/api/xiaozhi_dns" -> {
                    val mode = try {
                        JSONObject(body.ifBlank { "{}" }).optString("mode")
                    } catch (e: Exception) {
                        ""
                    }
                    val ok = XiaozhiDns.setMode(mode)
                    val resp = if (ok) {
                        XiaozhiDns.statusJson()
                    } else {
                        JSONObject().put("success", false).put("error", "Chế độ DNS không hợp lệ: $mode")
                    }
                    writeResponse(
                        sock.getOutputStream(),
                        if (ok) 200 else 400,
                        "application/json; charset=utf-8",
                        resp.toString()
                    )
                }
                method == "POST" && path == "/api/xiaozhi_dns/test" -> {
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        XiaozhiDns.testJson().toString()
                    )
                }
                method == "GET" && path == "/api/app_update" -> {
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        AppApkUpdater.statusJson().toString()
                    )
                }
                method == "POST" && path == "/api/app_update/check" -> {
                    val repo = try {
                        JSONObject(body.ifBlank { "{}" }).optString("github_repo").ifBlank { null }
                    } catch (_: Exception) {
                        null
                    }
                    val resp = AppApkUpdater.checkGithubBlocking(repo)
                    writeResponse(
                        sock.getOutputStream(),
                        if (resp.optBoolean("success", true) && !resp.has("error")) 200 else 400,
                        "application/json; charset=utf-8",
                        resp.toString()
                    )
                }
                method == "POST" && path == "/api/app_update/github" -> {
                    val repo = try {
                        JSONObject(body.ifBlank { "{}" }).optString("github_repo").ifBlank { null }
                    } catch (_: Exception) {
                        null
                    }
                    val resp = AppApkUpdater.startGithubUpdate(repo)
                    writeResponse(
                        sock.getOutputStream(),
                        if (resp.optBoolean("success") || resp.optBoolean("started")) 200 else 400,
                        "application/json; charset=utf-8",
                        resp.toString()
                    )
                }
                method == "GET" && path == "/api/config" -> {
                    val json = SelfControlStore.buildGetConfigJson()
                    val ctx = appContext
                    if (ctx != null) {
                        try {
                            val id = com.ubtrobot.mini.speech.framework.demo.XiaozhiDeviceIdentityStore.getOrCreate(ctx)
                            json.put("client_id", id.clientId)
                        } catch (e: Exception) {
                            Log.w(TAG, "config client_id: ${e.message}")
                        }
                    }
                    writeResponse(sock.getOutputStream(), 200, "application/json; charset=utf-8", json.toString())
                }
                method == "POST" && path == "/api/config" -> {
                    val bodyJson = JSONObject(body.ifBlank { "{}" })
                    var result = try {
                        SelfControlStore.applyPostConfig(bodyJson)
                    } catch (e: Exception) {
                        SelfControlStore.SaveResult(false, false, e.message)
                    }
                    var clientChanged = false
                    val ctx = appContext
                    if (result.success && ctx != null && bodyJson.has("client_id")) {
                        try {
                            val before = com.ubtrobot.mini.speech.framework.demo.XiaozhiDeviceIdentityStore.getOrCreate(ctx).clientId
                            val after = com.ubtrobot.mini.speech.framework.demo.XiaozhiDeviceIdentityStore
                                .setClientId(ctx, bodyJson.optString("client_id", "")).clientId
                            clientChanged = !before.equals(after, ignoreCase = true)
                        } catch (e: Exception) {
                            Log.w(TAG, "config set client_id: ${e.message}")
                        }
                    }
                    val identityChanged = result.identityChanged || clientChanged
                    val resp = JSONObject().apply {
                        put("success", result.success)
                        if (result.error != null) put("error", result.error)
                        put("identity_changed", identityChanged)
                        put("device_id", SelfControlStore.resolveDeviceId())
                        if (ctx != null) {
                            try {
                                put("client_id", com.ubtrobot.mini.speech.framework.demo.XiaozhiDeviceIdentityStore.getOrCreate(ctx).clientId)
                            } catch (_: Exception) { }
                        }
                    }
                    // Respond first — never block HTTP on dispose/recreate WS session
                    writeResponse(
                        sock.getOutputStream(),
                        if (result.success) 200 else 400,
                        "application/json; charset=utf-8",
                        resp.toString()
                    )
                    if (result.success && identityChanged) {
                        scheduleIdentityChanged()
                    }
                }
                method == "POST" && path == "/api/dismiss_qr" -> {
                    val msg = try {
                        com.ubtrobot.mini.speech.framework.demo.DemoSpeech.selfControlHideConfigPage()
                    } catch (e: Exception) {
                        Log.w(TAG, "dismiss_qr: ${e.message}")
                        "Không tắt được mã QR."
                    }
                    val resp = JSONObject().apply {
                        put("success", true)
                        put("message", msg)
                    }
                    writeResponse(sock.getOutputStream(), 200, "application/json; charset=utf-8", resp.toString())
                }
                method == "GET" && path == "/api/pair_status" -> {
                    val ctx = appContext
                    val resp = if (ctx == null) {
                        JSONObject().put("success", false).put("error", "server chưa sẵn sàng")
                    } else {
                        SelfControlPairing.check(ctx)
                    }
                    writeResponse(sock.getOutputStream(), 200, "application/json; charset=utf-8", resp.toString())
                }
                // WireOS-style: POST OTA 1 lần → mã 6 số ngay (body: device_id, client_id)
                method == "POST" && path == "/api/generate_code" -> {
                    val ctx = appContext
                    val req = try {
                        JSONObject(body.ifBlank { "{}" })
                    } catch (_: Exception) {
                        JSONObject()
                    }
                    val resp = if (ctx == null) {
                        JSONObject().put("success", false).put("status", "error")
                            .put("error", "server chưa sẵn sàng")
                    } else {
                        try {
                            SelfControlPairing.generateCode(
                                ctx,
                                req.optString("device_id", "").ifBlank { null },
                                req.optString("client_id", "").ifBlank { null }
                            )
                        } catch (e: Exception) {
                            JSONObject().put("success", false).put("status", "error")
                                .put("error", e.message ?: "fail")
                        }
                    }
                    writeResponse(sock.getOutputStream(), 200, "application/json; charset=utf-8", resp.toString())
                }
                method == "GET" && path == "/api/actions" -> {
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        SelfControlRobotTryout.listActions().toString()
                    )
                }
                method == "GET" && path == "/api/expresses" -> {
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        SelfControlRobotTryout.listExpresses().toString()
                    )
                }
                method == "POST" && path == "/api/play_skill" -> {
                    val req = try {
                        JSONObject(body.ifBlank { "{}" })
                    } catch (_: Exception) {
                        JSONObject()
                    }
                    val resp = SelfControlRobotTryout.playSkill(
                        req.optString("name", ""),
                        req.optBoolean("music", true)
                    )
                    writeResponse(
                        sock.getOutputStream(),
                        if (resp.optBoolean("success")) 200 else 400,
                        "application/json; charset=utf-8",
                        resp.toString()
                    )
                }
                method == "POST" && path == "/api/play_express" -> {
                    val name = try {
                        JSONObject(body.ifBlank { "{}" }).optString("name", "")
                    } catch (_: Exception) {
                        ""
                    }
                    val resp = SelfControlRobotTryout.playExpress(name)
                    writeResponse(
                        sock.getOutputStream(),
                        if (resp.optBoolean("success")) 200 else 400,
                        "application/json; charset=utf-8",
                        resp.toString()
                    )
                }
                method == "POST" && path == "/api/stop_tryout" -> {
                    val resp = SelfControlRobotTryout.stopAll()
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        resp.toString()
                    )
                }
                method == "GET" && path == "/api/share_link" -> {
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        SelfControlQuickShare.statusJson().toString()
                    )
                }
                method == "POST" && path == "/api/share_link" -> {
                    sock.soTimeout = 90_000
                    val o = try {
                        JSONObject(body.ifBlank { "{}" })
                    } catch (_: Exception) {
                        JSONObject()
                    }
                    val resp = when (o.optString("action", "create")) {
                        "stop" -> {
                            SelfControlQuickShare.stop()
                            SelfControlQuickShare.statusJson().put("message", "Đã tắt link")
                        }
                        else -> SelfControlQuickShare.createLink()
                    }
                    writeResponse(
                        sock.getOutputStream(),
                        if (resp.optBoolean("success", true)) 200 else 500,
                        "application/json; charset=utf-8",
                        resp.toString()
                    )
                }
                method == "GET" && path == "/api/live_status" -> {
                    val resp = JSONObject().apply {
                        put("success", true)
                        put("intercom", SelfControlIntercom.statusJson())
                        put("tunnel", SelfControlTunnelBridge.statusJson())
                        put("share", SelfControlQuickShare.statusJson())
                        put("lan_url", configUrl())
                        put("ws_intercom", "ws://${lanIpv4() ?: "127.0.0.1"}:$PORT/ws/intercom")
                        put("cam_mjpeg", "${configUrl()}/cam/mjpeg")
                    }
                    writeResponse(sock.getOutputStream(), 200, "application/json; charset=utf-8", resp.toString())
                }
                method == "POST" && path == "/api/intercom_mute" -> {
                    val o = try {
                        JSONObject(body.ifBlank { "{}" })
                    } catch (_: Exception) {
                        JSONObject()
                    }
                    SelfControlIntercom.setMutes(
                        if (o.has("robot_tx_muted")) o.optBoolean("robot_tx_muted") else null,
                        if (o.has("phone_tx_muted")) o.optBoolean("phone_tx_muted") else null
                    )
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        SelfControlIntercom.statusJson().toString()
                    )
                }
                method == "GET" && path == "/api/tunnel" -> {
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        SelfControlTunnelBridge.statusJson().toString()
                    )
                }
                method == "POST" && path == "/api/tunnel" -> {
                    val o = try {
                        JSONObject(body.ifBlank { "{}" })
                    } catch (_: Exception) {
                        JSONObject()
                    }
                    val action = o.optString("action", "save")
                    val resp = when (action) {
                        "start" -> {
                            if (o.has("relay_url")) {
                                SelfControlTunnelBridge.applyConfig(o.optString("relay_url"), false)
                            }
                            SelfControlTunnelBridge.start()
                            SelfControlTunnelBridge.statusJson()
                        }
                        "stop" -> {
                            SelfControlTunnelBridge.stop()
                            SelfControlTunnelBridge.statusJson().put("message", "Đã dừng tunnel")
                        }
                        else -> SelfControlTunnelBridge.applyConfig(
                            o.optString("relay_url", SelfControlStore.getTunnelRelayUrl()),
                            o.optBoolean("auto_start", true)
                        )
                    }
                    writeResponse(
                        sock.getOutputStream(), 200, "application/json; charset=utf-8",
                        resp.toString()
                    )
                }
                else -> writeResponse(sock.getOutputStream(), 404, "text/plain", "Not Found")
            }
        } catch (e: Exception) {
            Log.w(TAG, "client: ${e.message}")
        } finally {
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun loadHtml(): String {
        val ctx = appContext ?: return "<html><body>Self-Control</body></html>"
        return try {
            ctx.assets.open("self_control.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: Exception) {
            Log.e(TAG, "load self_control.html: ${e.message}")
            "<html><body>Missing self_control.html</body></html>"
        }
    }

    private fun assetContentType(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "html", "htm" -> "text/html; charset=utf-8"
        "css" -> "text/css; charset=utf-8"
        "js" -> "application/javascript; charset=utf-8"
        "json" -> "application/json; charset=utf-8"
        "svg" -> "image/svg+xml"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "mp3" -> "audio/mpeg"
        "woff" -> "font/woff"
        "ttf" -> "font/ttf"
        else -> "application/octet-stream"
    }

    private fun writeAsset(sock: Socket, assetName: String, contentType: String) {
        val ctx = appContext
        if (ctx == null) {
            writeResponse(sock.getOutputStream(), 404, "text/plain", "No context")
            return
        }
        try {
            val bytes = ctx.assets.open(assetName).use { it.readBytes() }
            val headers = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: $contentType\r\n")
                append("Content-Length: ${bytes.size}\r\n")
                append("Cache-Control: no-cache\r\n")
                append("Access-Control-Allow-Origin: *\r\n")
                append("Connection: close\r\n")
                append("\r\n")
            }.toByteArray(Charsets.US_ASCII)
            val out = sock.getOutputStream()
            out.write(headers)
            out.write(bytes)
            out.flush()
        } catch (e: Exception) {
            Log.w(TAG, "asset $assetName: ${e.message}")
            writeResponse(sock.getOutputStream(), 404, "text/plain", "Not Found")
        }
    }

    /** Đọc header HTTP đến CRLF CRLF (không dùng BufferedReader — giữ body binary nguyên). */
    private fun readHttpHeaders(input: InputStream): String? {
        val buf = ByteArrayOutputStream(1024)
        var state = 0
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() > 0) String(buf.toByteArray(), Charsets.US_ASCII) else null
            buf.write(b)
            when (state) {
                0 -> state = if (b == '\r'.code) 1 else 0
                1 -> state = if (b == '\n'.code) 2 else 0
                2 -> state = if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) {
                    return String(buf.toByteArray(), Charsets.US_ASCII).trimEnd('\r', '\n')
                } else {
                    state = 0
                }
            }
            if (buf.size() > 65_536) return null
        }
    }

    private fun readExact(input: InputStream, len: Int): ByteArray {
        val out = ByteArray(len)
        var off = 0
        while (off < len) {
            val n = input.read(out, off, len - off)
            if (n < 0) break
            off += n
        }
        return if (off == len) out else out.copyOf(off)
    }

    private fun queryParam(query: String, key: String): String? {
        if (query.isEmpty()) return null
        for (part in query.split('&')) {
            val k = part.substringBefore('=')
            if (k == key) {
                return try {
                    java.net.URLDecoder.decode(part.substringAfter('='), "UTF-8")
                } catch (_: Exception) {
                    part.substringAfter('=')
                }
            }
        }
        return null
    }

    /** Path kiểu /sk-proj-… /AIza… — user dán nhầm key lên thanh địa chỉ. */
    private fun looksLikePastedApiKeyPath(path: String): Boolean {
        val p = path.trim('/').lowercase()
        if (p.length < 20) return false
        return p.startsWith("sk-") ||
            p.startsWith("sk_") ||
            p.startsWith("aiza") ||
            p.startsWith("xai-") ||
            p.startsWith("gsk-") ||
            p.startsWith("gsk_")
    }

    private fun writeRedirect(out: OutputStream, location: String) {
        val headers = buildString {
            append("HTTP/1.1 302 Found\r\n")
            append("Location: $location\r\n")
            append("Content-Length: 0\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        out.write(headers)
        out.flush()
    }

    private fun writeResponse(out: OutputStream, code: Int, contentType: String, body: String) {
        val bytes = body.toByteArray(Charset.forName("UTF-8"))
        val status = when (code) {
            200 -> "200 OK"
            204 -> "204 No Content"
            400 -> "400 Bad Request"
            302 -> "302 Found"
            else -> "404 Not Found"
        }
        val headers = buildString {
            append("HTTP/1.1 $status\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Cache-Control: no-store, no-cache, must-revalidate\r\n")
            append("Pragma: no-cache\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n")
            append("Access-Control-Allow-Headers: Content-Type\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }.toByteArray(Charsets.US_ASCII)
        out.write(headers)
        if (bytes.isNotEmpty()) out.write(bytes)
        out.flush()
    }
}

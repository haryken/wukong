package com.ubtrobot.mini.speech.framework.demo

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Cập nhật APK từ GitHub Release hoặc file upload qua web :8080.
 * Mắt hiện DOWNLOAD → INSTALL → OK / FAIL (và ALLOW INS nếu thiếu quyền cài nguồn lạ).
 */
object AppApkUpdater {
  private const val TAG = "AppApkUpdater"
  private const val ACTION_INSTALL_STATUS =
    "com.ubtrobot.mini.speech.framework.demo.APK_INSTALL_STATUS"
  const val DEFAULT_GITHUB_REPO = "haryken/wukong"
  /** Giới hạn APK upload/tải (~120 MB). */
  const val MAX_APK_BYTES = 200L * 1024L * 1024L

  private val busy = AtomicBoolean(false)
  private val pool = Executors.newSingleThreadExecutor { r ->
    Thread(r, "AppApkUpdater").apply { isDaemon = true }
  }
  private val http: OkHttpClient by lazy {
    OkHttpClient.Builder()
      .connectTimeout(30, TimeUnit.SECONDS)
      .readTimeout(5, TimeUnit.MINUTES)
      .writeTimeout(5, TimeUnit.MINUTES)
      .dns(XiaozhiDns)
      .followRedirects(true)
      .followSslRedirects(true)
      .build()
  }

  @Volatile private var app: Context? = null
  @Volatile private var phase = "idle"
  @Volatile private var message = ""
  @Volatile private var progressPct = -1
  @Volatile private var lastOk = false
  @Volatile private var lastAt = 0L
  @Volatile private var githubRepo = DEFAULT_GITHUB_REPO
  @Volatile private var latestTag: String? = null
  @Volatile private var latestApkName: String? = null
  @Volatile private var latestApkUrl: String? = null
  @Volatile private var latestApkBytes: Long = 0L
  @Volatile private var receiverRegistered = false

  fun init(context: Context) {
    app = context.applicationContext
    ensureReceiver(context.applicationContext)
    // Không tự bật AccessibilityService lúc khởi động vì ConnectionRecord của Accessibility
    // làm Android Studio báo "Couldn't terminate previous instance of app".
    // Ưu tiên Device Owner (cài ngầm 100%, không cần AccessibilityService).
  }

  fun statusJson(): JSONObject {
    val ctx = app
    val pi = try {
      ctx?.packageManager?.getPackageInfo(ctx.packageName, 0)
    } catch (_: Exception) {
      null
    }
    return JSONObject().apply {
      put("success", true)
      put("busy", busy.get())
      put("phase", phase)
      put("message", message)
      put("progress_pct", progressPct)
      put("last_ok", lastOk)
      put("last_at", lastAt)
      put("github_repo", githubRepo)
      put("installed_version_name", pi?.versionName ?: "?")
      put("installed_version_code", pi?.versionCode ?: 0)
      put("last_update_time", pi?.lastUpdateTime ?: 0L)
      put("server_pid", android.os.Process.myPid())
      put("can_install_packages", canInstallPackages(ctx))
      put("device_owner", AppDeviceAdminReceiver.isDeviceOwner(ctx))
      put("auto_click_enabled", isAutoClickerEnabled(ctx))
      put("latest_tag", latestTag)
      put("latest_apk_name", latestApkName)
      put("latest_apk_url", latestApkUrl)
      put("latest_apk_bytes", latestApkBytes)
    }
  }

  /** Tra GitHub Release mới nhất (có asset .apk). Chặn tới vài giây. */
  fun checkGithubBlocking(repo: String? = null): JSONObject {
    val r = (repo?.trim()?.takeIf { it.isNotEmpty() } ?: githubRepo)
    githubRepo = r
    return try {
      setPhase("check", "Đang hỏi GitHub $r …")
      val url = "https://api.github.com/repos/$r/releases/latest"
      val req = Request.Builder()
        .url(url)
        .header("Accept", "application/vnd.github+json")
        .header("User-Agent", "AlphaMini-SelfControl")
        .build()
      http.newCall(req).execute().use { resp ->
        val body = resp.body()?.string().orEmpty()
        if (!resp.isSuccessful) {
          fail("GitHub HTTP ${resp.code()}: ${body.take(200)}")
          return statusJson().put("success", false).put("error", message)
        }
        val root = JSONObject(body)
        latestTag = root.optString("tag_name").ifEmpty { root.optString("name") }
        val assets = root.optJSONArray("assets") ?: JSONArray()
        var apkUrl: String? = null
        var apkName: String? = null
        var apkBytes = 0L
        for (i in 0 until assets.length()) {
          val a = assets.optJSONObject(i) ?: continue
          val name = a.optString("name")
          if (!name.endsWith(".apk", ignoreCase = true)) continue
          apkName = name
          apkUrl = a.optString("browser_download_url").ifEmpty {
            a.optString("url")
          }
          apkBytes = a.optLong("size")
          break
        }
        if (apkUrl.isNullOrBlank()) {
          latestApkName = null
          latestApkUrl = null
          latestApkBytes = 0L
          setPhase("idle", "Release $latestTag không có file .apk — hãy upload tay hoặc thêm asset APK lên GitHub")
          return statusJson().put("success", false).put("error", message)
        }
        latestApkName = apkName
        latestApkUrl = apkUrl
        latestApkBytes = apkBytes
        setPhase("idle", "Có bản $latestTag · $apkName (${apkBytes / 1024 / 1024} MB)")
        statusJson()
      }
    } catch (e: Exception) {
      fail("Check GitHub: ${e.message}")
      statusJson().put("success", false).put("error", message)
    }
  }

  fun startGithubUpdate(repo: String? = null): JSONObject {
    if (!busy.compareAndSet(false, true)) {
      return statusJson().put("success", false).put("error", "Đang cập nhật — chờ xong")
    }
    pool.execute {
      var keepBusyForInstall = false
      try {
        if (!repo.isNullOrBlank()) githubRepo = repo.trim()
        val check = checkGithubBlocking(githubRepo)
        if (!check.optBoolean("success", true) || check.has("error") || latestApkUrl.isNullOrBlank()) {
          return@execute
        }
        val url = latestApkUrl!!
        eyes("DOWNLOAD")
        setPhase("download", "Đang tải $latestApkName …")
        val apk = downloadToCache(url, latestApkName ?: "update.apk")
          ?: run {
            fail("Tải APK thất bại")
            return@execute
          }
        keepBusyForInstall = installApkFile(apk)
      } catch (e: Exception) {
        fail(e.message ?: "lỗi")
      } finally {
        if (!keepBusyForInstall) busy.set(false)
      }
    }
    return statusJson().put("success", true).put("started", true)
  }

  /** Stream APK trực tiếp từ HTTP socket xuống file (chỉ dùng 64 KB RAM) rồi cài nền. */
  fun startUploadInstallFromStream(
    input: InputStream,
    contentLength: Long,
    fileName: String?
  ): JSONObject {
    if (contentLength <= 0L) {
      return statusJson().put("success", false).put("error", "File APK rỗng")
    }
    if (contentLength > MAX_APK_BYTES) {
      return statusJson().put(
        "success",
        false
      ).put("error", "APK quá lớn (tối đa ${MAX_APK_BYTES / 1024 / 1024} MB)")
    }
    if (!busy.compareAndSet(false, true)) {
      return statusJson().put("success", false).put("error", "Đang cập nhật — chờ xong")
    }
    val name = (fileName ?: "upload.apk").replace(Regex("[^A-Za-z0-9._-]"), "_")
    val dir = updateDir()
    val apk = File(dir, name)
    var totalRead = 0L
    val head = ByteArray(4)
    var headLen = 0
    try {
      eyes("DOWNLOAD")
      setPhase("download", "Đang nhận APK (0 / ${contentLength / 1024 / 1024} MB)…")
      val buf = ByteArray(64 * 1024)
      var lastReport = 0L
      FileOutputStream(apk).use { out ->
        while (totalRead < contentLength) {
          val toRead = minOf(buf.size.toLong(), contentLength - totalRead).toInt()
          val n = input.read(buf, 0, toRead)
          if (n <= 0) break
          if (headLen < 4) {
            val copy = minOf(4 - headLen, n)
            System.arraycopy(buf, 0, head, headLen, copy)
            headLen += copy
          }
          out.write(buf, 0, n)
          totalRead += n
          if (totalRead - lastReport >= 4L * 1024L * 1024L) {
            lastReport = totalRead
            progressPct = ((totalRead * 100L) / contentLength).toInt().coerceIn(0, 100)
            setPhase(
              "download",
              "Đang nhận APK (${totalRead / 1024 / 1024} / ${contentLength / 1024 / 1024} MB)…"
            )
          }
        }
      }
      if (totalRead != contentLength) {
        apk.delete()
        busy.set(false)
        fail("Upload bị ngắt ($totalRead / $contentLength bytes)")
        return statusJson().put("success", false).put("error", message)
      }
      if (headLen < 4 || !looksLikeApk(head)) {
        apk.delete()
        busy.set(false)
        fail("Không phải file APK (thiếu ZIP/PK header)")
        return statusJson().put("success", false).put("error", message)
      }
    } catch (e: Exception) {
      apk.delete()
      busy.set(false)
      fail("Nhận APK lỗi: ${e.message}")
      return statusJson().put("success", false).put("error", message)
    }
    pool.execute {
      var keepBusyForInstall = false
      try {
        keepBusyForInstall = installApkFile(apk)
      } catch (e: Exception) {
        fail(e.message ?: "lỗi")
      } finally {
        if (!keepBusyForInstall) busy.set(false)
      }
    }
    return statusJson().put("success", true).put("started", true)
  }

  /** Lưu bytes APK rồi cài (chạy nền). */
  fun startUploadInstall(bytes: ByteArray, fileName: String?): JSONObject {
    if (bytes.isEmpty()) {
      return statusJson().put("success", false).put("error", "File APK rỗng")
    }
    if (bytes.size.toLong() > MAX_APK_BYTES) {
      return statusJson().put("success", false).put("error", "APK quá lớn (tối đa ${MAX_APK_BYTES / 1024 / 1024} MB)")
    }
    if (!looksLikeApk(bytes)) {
      return statusJson().put("success", false).put("error", "Không phải file APK (thiếu ZIP/PK header)")
    }
    if (!busy.compareAndSet(false, true)) {
      return statusJson().put("success", false).put("error", "Đang cập nhật — chờ xong")
    }
    val name = (fileName ?: "upload.apk").replace(Regex("[^A-Za-z0-9._-]"), "_")
    pool.execute {
      var keepBusyForInstall = false
      try {
        eyes("DOWNLOAD")
        setPhase("download", "Đã nhận ${bytes.size / 1024} KB — ghi file…")
        val dir = updateDir()
        val apk = File(dir, name)
        FileOutputStream(apk).use { it.write(bytes) }
        keepBusyForInstall = installApkFile(apk)
      } catch (e: Exception) {
        fail(e.message ?: "lỗi")
      } finally {
        if (!keepBusyForInstall) busy.set(false)
      }
    }
    return statusJson().put("success", true).put("started", true)
  }

  /** @return true nếu vẫn busy (chờ PackageInstaller / user xác nhận). */
  private fun installApkFile(apk: File): Boolean {
    val ctx = app ?: run {
      fail("Chưa init")
      return false
    }
    if (!apk.exists() || apk.length() < 1000) {
      fail("File APK không hợp lệ")
      return false
    }
    if (!ensureInstallPermission(ctx)) {
      return false
    }
    eyes("INSTALL")
    setPhase("install", "Đang cài ${apk.name} (${apk.length() / 1024} KB)…")
    val deviceOwner = AppDeviceAdminReceiver.isDeviceOwner(ctx)
    try {
      // Dọn các session PackageInstaller cũ bị treo để tránh kẹt & tốn bộ nhớ /data/app/vmdl*.tmp.
      try {
        val installer = ctx.packageManager.packageInstaller
        installer.mySessions.forEach { s ->
          try {
            installer.abandonSession(s.sessionId)
          } catch (_: Exception) {
          }
        }
      } catch (_: Exception) {
      }

      if (deviceOwner) {
        // Device Owner: PackageInstaller cài ngầm 100%, không hiện hộp thoại xác nhận trên màn hình.
        Log.i(TAG, "Device Owner active → silent PackageInstaller install")
        installViaPackageInstaller(ctx, apk)
        return true
      }

      // Chưa có Device Owner: fallback sang Intent + ApkInstallAutoClicker.
      ApkInstallAutoClicker.arm(ctx)
      val wasRunning = ApkInstallAutoClicker.isRunning(ctx)
      ApkInstallAutoClicker.ensureEnabled(ctx, forceKickIfNotRunning = true)
      if (!wasRunning) {
        try {
          Thread.sleep(600)
        } catch (_: InterruptedException) {
        }
      }

      if (Build.VERSION.SDK_INT < 29) {
        installViaIntent(ctx, apk)
        setPhase("install", "Đang mở trình cài đặt — xác nhận trên màn hình nếu hiện…")
        pool.execute {
          try {
            Thread.sleep(180_000)
          } catch (_: InterruptedException) {
          }
          if (busy.compareAndSet(true, false) && phase == "install") {
            fail("Quá thời gian cài APK — thử lại")
          }
        }
        return true
      }

      installViaPackageInstaller(ctx, apk)
      return true
    } catch (e: Exception) {
      Log.w(TAG, "install fail → fallback Intent: ${e.message}")
      try {
        installViaIntent(ctx, apk)
        setPhase("install", "Đang mở trình cài đặt — robot sẽ tự bấm Cài đặt…")
        return true
      } catch (e2: Exception) {
        fail("Cài APK: ${e2.message}")
        return false
      }
    }
  }

  private fun installViaPackageInstaller(ctx: Context, apk: File) {
    val installer = ctx.packageManager.packageInstaller
    val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      params.setInstallReason(PackageManager.INSTALL_REASON_USER)
    }
    val sessionId = installer.createSession(params)
    val session = installer.openSession(sessionId)
    try {
      apk.inputStream().use { input ->
        session.openWrite("base.apk", 0, apk.length()).use { out ->
          val buf = ByteArray(64 * 1024)
          while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
          }
          session.fsync(out)
        }
      }
      val intent = Intent(ACTION_INSTALL_STATUS).setPackage(ctx.packageName)
      // FLAG_MUTABLE = 0x02000000 (API 31+) — compileSdk 28 không có hằng này.
      var flags = PendingIntent.FLAG_UPDATE_CURRENT
      if (Build.VERSION.SDK_INT >= 31) {
        flags = flags or 0x02000000
      }
      val pi = PendingIntent.getBroadcast(ctx, sessionId, intent, flags)
      session.commit(pi.intentSender)
      setPhase("install", "Đã gửi lệnh cài — chờ hệ thống…")
    } catch (e: Exception) {
      try {
        session.abandon()
      } catch (_: Exception) {
      }
      throw e
    } finally {
      try {
        session.close()
      } catch (_: Exception) {
      }
    }
  }

  private fun installViaIntent(ctx: Context, apk: File) {
    val uri: Uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
      FileProvider.getUriForFile(ctx, "${ctx.packageName}.fileprovider", apk)
    } else {
      Uri.fromFile(apk)
    }
    val intent = Intent(Intent.ACTION_VIEW).apply {
      setDataAndType(uri, "application/vnd.android.package-archive")
      addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    ctx.startActivity(intent)
  }

  private fun downloadToCache(url: String, fileName: String): File? {
    val req = Request.Builder()
      .url(url)
      .header("User-Agent", "AlphaMini-SelfControl")
      .header("Accept", "application/octet-stream")
      .build()
    http.newCall(req).execute().use { resp ->
      if (!resp.isSuccessful) {
        message = "HTTP ${resp.code()} khi tải APK"
        return null
      }
      val body = resp.body() ?: return null
      val len = body.contentLength()
      if (len > MAX_APK_BYTES) {
        message = "APK quá lớn"
        return null
      }
      val dir = updateDir()
      val outFile = File(dir, fileName)
      var written = 0L
      body.byteStream().use { input ->
        FileOutputStream(outFile).use { output ->
          val buf = ByteArray(64 * 1024)
          while (true) {
            val n = input.read(buf)
            if (n < 0) break
            written += n
            if (written > MAX_APK_BYTES) {
              outFile.delete()
              message = "APK quá lớn"
              return null
            }
            output.write(buf, 0, n)
            if (written % (2 * 1024 * 1024) < n) {
              progressPct = if (len > 0) ((written * 100L) / len).toInt().coerceIn(0, 100) else -1
              val pctTxt = if (progressPct >= 0) " ($progressPct%)" else ""
              setPhase("download", "Đã tải ${written / 1024 / 1024} MB$pctTxt…")
            }
          }
        }
      }
      outFile.inputStream().use { ins ->
        val head = ByteArray(4)
        val n = ins.read(head)
        if (n < 4 || !looksLikeApk(head)) {
          outFile.delete()
          message = "File tải về không phải APK"
          return null
        }
      }
      return outFile
    }
  }

  private fun looksLikeApk(bytes: ByteArray): Boolean {
    if (bytes.size < 4) return false
    // ZIP local file header PK\x03\x04
    return bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte()
  }

  private fun updateDir(): File {
    val ctx = app ?: throw IllegalStateException("no ctx")
    val dir = File(ctx.cacheDir, "apk_update")
    if (!dir.exists()) dir.mkdirs()
    return dir
  }

  private fun canInstallPackages(ctx: Context?): Boolean {
    if (ctx == null) return false
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      ctx.packageManager.canRequestPackageInstalls()
    } else {
      // Android ≤7: công tắc "Unknown sources" toàn máy (robot mặc định tắt → installer chặn im lặng).
      @Suppress("DEPRECATION")
      Settings.Secure.getInt(ctx.contentResolver, Settings.Secure.INSTALL_NON_MARKET_APPS, 0) == 1
    }
  }

  private fun isAutoClickerEnabled(ctx: Context?): Boolean {
    if (ctx == null) return false
    val enabled = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
      ?: return false
    return enabled.contains("${ctx.packageName}/${ApkInstallAutoClicker::class.java.name}")
  }

  private fun ensureInstallPermission(ctx: Context): Boolean {
    if (canInstallPackages(ctx)) return true
    eyes("ALLOW INS")
    setPhase("need_permission", "Bật quyền cài app từ nguồn không xác định")
    try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
        val i = Intent(
          Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
          Uri.parse("package:${ctx.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(i)
      }
    } catch (e: Exception) {
      Log.w(TAG, "open unknown sources: ${e.message}")
    }
    fail(
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) "Thiếu quyền cài APK — bật Allow from this source rồi bấm lại"
      else "Robot chặn cài app ngoài — chạy: adb shell settings put secure install_non_market_apps 1"
    )
    return false
  }

  private fun ensureReceiver(ctx: Context) {
    if (receiverRegistered) return
    try {
      // compileSdk 28: chỉ có registerReceiver(receiver, filter). Intent đã setPackage → đủ hẹp.
      ctx.registerReceiver(installReceiver, IntentFilter(ACTION_INSTALL_STATUS))
      receiverRegistered = true
    } catch (e: Exception) {
      Log.w(TAG, "registerReceiver: ${e.message}")
    }
  }

  private val installReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context?, intent: Intent?) {
      if (intent == null) return
      // Cả process chính lẫn :speech đều đăng ký receiver — chỉ process đã khởi động cài mới xử lý,
      // tránh mở màn hình xác nhận 2 lần.
      if (!busy.get()) return
      val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
      val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: ""
      when (status) {
        PackageInstaller.STATUS_PENDING_USER_ACTION -> {
          val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
          if (confirm != null && context != null) {
            ApkInstallAutoClicker.arm(context)
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
              context.startActivity(confirm)
              setPhase("install", "Xác nhận cài trên màn hình robot…")
              eyes("INSTALL")
            } catch (e: Exception) {
              fail("Không mở được màn hình xác nhận: ${e.message}")
            }
          }
        }
        PackageInstaller.STATUS_SUCCESS -> {
          busy.set(false)
          ok("Cài APK thành công — robot sẽ khởi động lại app")
        }
        else -> {
          busy.set(false)
          fail("Cài thất bại ($status): $msg")
        }
      }
    }
  }

  private fun eyes(code: String) {
    try {
      ActivationEyeDisplay.showStickyStatusCode(code)
    } catch (e: Exception) {
      Log.w(TAG, "eyes $code: ${e.message}")
    }
  }

  private fun setPhase(p: String, msg: String) {
    phase = p
    message = msg
    if (p == "idle" || p == "check") progressPct = -1
    if (p == "install" || p == "await_user") progressPct = 100
    Log.i(TAG, "[$p] $msg")
  }

  private fun ok(msg: String) {
    lastOk = true
    lastAt = System.currentTimeMillis()
    progressPct = 100
    setPhase("done", msg)
    eyes("OK")
    try {
      Thread.sleep(2500)
      ActivationEyeDisplay.clearStickyStatus("apk-ok")
    } catch (_: Exception) {
    }
  }

  private fun fail(msg: String) {
    lastOk = false
    lastAt = System.currentTimeMillis()
    setPhase("error", msg)
    Log.e(TAG, msg)
    eyes("FAIL")
    try {
      Thread.sleep(3000)
      ActivationEyeDisplay.clearStickyStatus("apk-fail")
    } catch (_: Exception) {
    }
  }
}

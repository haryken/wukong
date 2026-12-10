package com.ubtrobot.mini.speech.framework.demo

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File

/**
 * Robot không có màn hình cảm ứng: tự bấm "Cài đặt" / "Xong" trên PackageInstaller
 * khi web :8080 vừa yêu cầu cài APK (chỉ trong cửa sổ [arm]).
 *
 * Lưu trạng thái arm bằng file trong filesDir (không dùng SharedPreferences MODE_MULTI_PROCESS)
 * để process :speech (web :8080) và process chính (AccessibilityService) luôn thấy nhau ngay lập tức.
 */
class ApkInstallAutoClicker : AccessibilityService() {

  companion object {
    private const val TAG = "ApkInstallAutoClicker"
    private const val ARM_FILE = "apk_auto_install_arm.txt"
    private const val ARM_WINDOW_MS = 10 * 60_000L

    /** Nút tiến tới của PackageInstaller AOSP 7 (Next → Install, rồi Done sau khi cài). */
    private val CLICK_IDS = listOf(
      "com.android.packageinstaller:id/ok_button",
      "com.android.packageinstaller:id/done_button"
    )
    private val CLICK_TEXTS = listOf("Install", "Cài đặt", "安装", "Next", "Tiếp", "下一步", "Done", "Xong", "完成")

    private fun armFile(ctx: Context): File = File(ctx.applicationContext.filesDir, ARM_FILE)

    /** Gọi trước khi mở màn hình cài (process nào cũng được). */
    @JvmStatic
    fun arm(ctx: Context) {
      try {
        val until = (System.currentTimeMillis() + ARM_WINDOW_MS).toString()
        val f = armFile(ctx)
        val tmp = File(f.parentFile, "$ARM_FILE.tmp")
        tmp.writeText(until, Charsets.UTF_8)
        if (!tmp.renameTo(f)) {
          f.writeText(until, Charsets.UTF_8)
          tmp.delete()
        }
        Log.i(TAG, "armed until=$until")
      } catch (t: Throwable) {
        Log.w(TAG, "arm: ${t.message}")
      }
    }

    @JvmStatic
    fun disarm(ctx: Context) {
      try {
        armFile(ctx).delete()
      } catch (_: Throwable) {
      }
    }

    @JvmStatic
    fun isArmed(ctx: Context): Boolean {
      return try {
        val f = armFile(ctx)
        if (!f.exists()) return false
        val until = f.readText(Charsets.UTF_8).trim().toLongOrNull() ?: 0L
        System.currentTimeMillis() < until
      } catch (_: Throwable) {
        false
      }
    }

    /** Kiểm tra service có đang thực sự được hệ thống bind và chạy không. */
    @JvmStatic
    fun isRunning(ctx: Context): Boolean {
      return try {
        val am = ctx.applicationContext.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
          ?: return false
        val list = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        list.any { info ->
          val si = info.resolveInfo?.serviceInfo ?: return@any false
          si.packageName == ctx.packageName && si.name == ApkInstallAutoClicker::class.java.name
        }
      } catch (_: Throwable) {
        false
      }
    }

    /**
     * Đảm bảo ApkInstallAutoClicker được bật VÀ đang thực sự kết nối.
     * Nếu setting đã có tên nhưng Android chưa re-bind (vd. sau adb install / force-stop),
     * sẽ toggle tắt rồi bật lại để ép AccessibilityManagerService bind ngay.
     */
    @JvmStatic
    fun ensureEnabled(ctx: Context, forceKickIfNotRunning: Boolean = false): Boolean {
      val cr = ctx.contentResolver
      val me = "${ctx.packageName}/${ApkInstallAutoClicker::class.java.name}"
      val cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
      val on = Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
      val inSetting = on && cur.split(':').any { it.equals(me, ignoreCase = true) }
      if (inSetting && (!forceKickIfNotRunning || isRunning(ctx))) {
        return true
      }
      if (ctx.checkCallingOrSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != PackageManager.PERMISSION_GRANTED) {
        Log.w(TAG, "chưa bật và thiếu WRITE_SECURE_SETTINGS — cần adb pm grant")
        return false
      }
      return try {
        val others = cur.split(':').filter { it.isNotBlank() && !it.equals(me, ignoreCase = true) }
        if (inSetting) {
          // Setting đã có nhưng service chưa bind → gỡ tạm rồi thêm lại để Android re-bind ngay.
          Log.i(TAG, "service có trong setting nhưng chưa bind → toggle re-bind")
          Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, others.joinToString(":"))
          try {
            Thread.sleep(200)
          } catch (_: InterruptedException) {
          }
        }
        val next = others + me
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next.joinToString(":"))
        Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        Log.i(TAG, "đã bật accessibility service")
        true
      } catch (t: Throwable) {
        Log.w(TAG, "ensureEnabled: ${t.message}")
        false
      }
    }
  }

  private val mainHandler = Handler(Looper.getMainLooper())
  private var lastClickAt = 0L

  override fun onServiceConnected() {
    val armed = isArmed(this)
    Log.i(TAG, "connected (armed=$armed)")
    if (armed) {
      scheduleClickRetries("onServiceConnected")
    }
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    if (event == null) return
    val pkg = event.packageName?.toString() ?: return
    if (pkg != "com.android.packageinstaller") return
    if (!isArmed(this)) {
      Log.d(TAG, "packageinstaller event nhưng chưa armed")
      return
    }
    tryClickCurrentWindow("event:${event.eventType}")
    // Một số màn hình PackageInstaller render nút hoặc bỏ chặn tap sau vài trăm ms → thử lại nhẹ.
    scheduleClickRetries("event-retry")
  }

  private fun scheduleClickRetries(reason: String) {
    tryClickCurrentWindow(reason)
    mainHandler.postDelayed({ tryClickCurrentWindow("$reason+400ms") }, 400L)
    mainHandler.postDelayed({ tryClickCurrentWindow("$reason+1000ms") }, 1000L)
  }

  private fun tryClickCurrentWindow(reason: String) {
    if (!isArmed(this)) return
    val now = System.currentTimeMillis()
    if (now - lastClickAt < 600L) return
    val root = rootInActiveWindow ?: return
    if (root.packageName?.toString() != "com.android.packageinstaller") return
    try {
      if (clickForwardButton(root, reason)) {
        lastClickAt = System.currentTimeMillis()
      }
    } catch (t: Throwable) {
      Log.w(TAG, "click ($reason): ${t.message}")
    }
  }

  private fun clickForwardButton(root: AccessibilityNodeInfo, reason: String): Boolean {
    for (id in CLICK_IDS) {
      val nodes = root.findAccessibilityNodeInfosByViewId(id) ?: continue
      for (n in nodes) {
        if (n.isEnabled && n.isVisibleToUser && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
          Log.i(TAG, "bấm $id \"${n.text}\" ($reason)")
          if (id.endsWith("done_button")) disarm(this)
          return true
        }
      }
    }
    for (label in CLICK_TEXTS) {
      val nodes = root.findAccessibilityNodeInfosByText(label) ?: continue
      for (n in nodes) {
        if (!n.isClickable || !n.isEnabled) continue
        if (!n.text?.toString().equals(label, ignoreCase = true)) continue
        if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
          Log.i(TAG, "bấm \"$label\" ($reason)")
          return true
        }
      }
    }
    return false
  }

  override fun onInterrupt() {}
}

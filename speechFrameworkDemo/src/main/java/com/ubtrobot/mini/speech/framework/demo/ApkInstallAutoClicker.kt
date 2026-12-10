package com.ubtrobot.mini.speech.framework.demo

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Robot không có màn hình cảm ứng: tự bấm "Cài đặt" / "Xong" trên PackageInstaller
 * khi web :8080 vừa yêu cầu cài APK (chỉ trong cửa sổ [arm]).
 *
 * Bật một lần qua adb:
 * `settings put secure enabled_accessibility_services <pkg>/<this class>` + `accessibility_enabled 1`.
 */
class ApkInstallAutoClicker : AccessibilityService() {

  companion object {
    private const val TAG = "ApkInstallAutoClicker"
    private const val PREFS = "apk_auto_install"
    private const val KEY_ARMED_UNTIL = "armed_until"
    private const val ARM_WINDOW_MS = 10 * 60_000L

    /** Nút tiến tới của PackageInstaller AOSP 7 (Next → Install, rồi Done sau khi cài). */
    private val CLICK_IDS = listOf(
      "com.android.packageinstaller:id/ok_button",
      "com.android.packageinstaller:id/done_button"
    )
    private val CLICK_TEXTS = listOf("Install", "Cài đặt", "安装", "Next", "Tiếp", "下一步", "Done", "Xong", "完成")

    /** Gọi trước khi mở màn hình cài (process nào cũng được — đọc qua MODE_MULTI_PROCESS). */
    @JvmStatic
    fun arm(ctx: Context) {
      prefs(ctx).edit().putLong(KEY_ARMED_UNTIL, System.currentTimeMillis() + ARM_WINDOW_MS).commit()
    }

    /**
     * Android gỡ service khỏi ENABLED_ACCESSIBILITY_SERVICES mỗi khi app bị force-stop.
     * Có WRITE_SECURE_SETTINGS (pm grant qua adb) thì tự thêm lại.
     */
    @JvmStatic
    fun ensureEnabled(ctx: Context): Boolean {
      val cr = ctx.contentResolver
      val me = "${ctx.packageName}/${ApkInstallAutoClicker::class.java.name}"
      val cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
      val on = Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
      if (on && cur.split(':').any { it.equals(me, ignoreCase = true) }) return true
      if (ctx.checkCallingOrSelfPermission("android.permission.WRITE_SECURE_SETTINGS") != PackageManager.PERMISSION_GRANTED) {
        Log.w(TAG, "chưa bật và thiếu WRITE_SECURE_SETTINGS — cần adb pm grant")
        return false
      }
      return try {
        val list = cur.split(':').filter { it.isNotBlank() && !it.equals(me, ignoreCase = true) } + me
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, list.joinToString(":"))
        Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        Log.i(TAG, "đã tự bật lại accessibility service")
        true
      } catch (t: Throwable) {
        Log.w(TAG, "ensureEnabled: ${t.message}")
        false
      }
    }

    @JvmStatic
    fun disarm(ctx: Context) {
      prefs(ctx).edit().remove(KEY_ARMED_UNTIL).commit()
    }

    @Suppress("DEPRECATION")
    private fun prefs(ctx: Context) =
      ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_MULTI_PROCESS)

    private fun isArmed(ctx: Context): Boolean =
      System.currentTimeMillis() < prefs(ctx).getLong(KEY_ARMED_UNTIL, 0L)
  }

  override fun onServiceConnected() {
    Log.i(TAG, "connected (armed=${isArmed(this)})")
    // Màn hình cài có thể đã mở trước khi service kịp bind — không có event mới nào nữa.
    if (isArmed(this)) {
      rootInActiveWindow?.let { root ->
        if (root.packageName?.toString() == "com.android.packageinstaller") clickForwardButton(root)
      }
    }
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    if (event == null) return
    if (event.packageName?.toString() != "com.android.packageinstaller") return
    if (!isArmed(this)) return
    val root = rootInActiveWindow ?: return
    try {
      clickForwardButton(root)
    } catch (t: Throwable) {
      Log.w(TAG, "click: ${t.message}")
    }
  }

  private fun clickForwardButton(root: AccessibilityNodeInfo) {
    for (id in CLICK_IDS) {
      val nodes = root.findAccessibilityNodeInfosByViewId(id) ?: continue
      for (n in nodes) {
        if (n.isEnabled && n.isVisibleToUser && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
          Log.i(TAG, "bấm $id \"${n.text}\"")
          if (id.endsWith("done_button")) disarm(this)
          return
        }
      }
    }
    for (label in CLICK_TEXTS) {
      val nodes = root.findAccessibilityNodeInfosByText(label) ?: continue
      for (n in nodes) {
        if (!n.isClickable || !n.isEnabled) continue
        if (!n.text?.toString().equals(label, ignoreCase = true)) continue
        if (n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
          Log.i(TAG, "bấm \"$label\"")
          return
        }
      }
    }
  }

  override fun onInterrupt() {}
}

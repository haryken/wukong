package com.ubtrobot.mini.speech.framework.demo

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.util.Log

/**
 * Device Owner receiver để robot cài cập nhật APK ngầm 100% qua PackageInstaller
 * (không cần màn hình xác nhận Vysor, không cần AccessibilityService, bền qua reboot).
 *
 * Kích hoạt một lần qua adb:
 * `adb shell dpm set-device-owner com.ubtrobot.mini.speech.framework.demo/.AppDeviceAdminReceiver`
 */
class AppDeviceAdminReceiver : DeviceAdminReceiver() {
  companion object {
    private const val TAG = "AppDeviceAdmin"

    @JvmStatic
    fun componentName(ctx: Context): ComponentName =
      ComponentName(ctx.applicationContext, AppDeviceAdminReceiver::class.java)

    @JvmStatic
    fun isDeviceOwner(ctx: Context?): Boolean {
      if (ctx == null) return false
      return try {
        val dpm = ctx.applicationContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
        dpm?.isDeviceOwnerApp(ctx.packageName) == true
      } catch (t: Throwable) {
        Log.w(TAG, "isDeviceOwner: ${t.message}")
        false
      }
    }
  }
}

package com.ubtrobot.mini.speech.framework.demo;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Nút nguồn / ROM tắt máy — đọc “Tạm biệt” (vi/en) nếu kịp trước khi process chết.
 * Skill SHUT_DOWN từ UI/MCP đi qua {@link MiniRobotActionInvoker#invokeShutDownSkill()}.
 */
public class ShutdownSoundReceiver extends BroadcastReceiver {
  private static final String TAG = "ShutdownSoundReceiver";

  @Override
  public void onReceive(Context context, Intent intent) {
    if (intent == null || intent.getAction() == null) return;
    String a = intent.getAction();
    Log.i(TAG, "action=" + a);
    if (!Intent.ACTION_SHUTDOWN.equals(a)
        && !"android.intent.action.QUICKBOOT_POWEROFF".equals(a)
        && !"com.android.internal.intent.action.REQUEST_SHUTDOWN".equals(a)) {
      return;
    }
    // goAsync: giữ receiver sống thêm vài giây để TTS kịp phát.
    final PendingResult pending = goAsync();
    new Thread(() -> {
      try {
        com.ubtrobot.mini.speech.framework.demo.selfcontrol.SystemSoundSettings.INSTANCE
            .init(context.getApplicationContext());
        com.ubtrobot.mini.speech.framework.demo.selfcontrol.SystemSoundSettings.INSTANCE
            .onSystemShutdownBroadcast();
      } catch (Throwable t) {
        Log.w(TAG, "overlay: " + t.getMessage());
      } finally {
        try {
          pending.finish();
        } catch (Throwable ignored) {
        }
      }
    }, "ShutdownSoundOverlay").start();
  }
}

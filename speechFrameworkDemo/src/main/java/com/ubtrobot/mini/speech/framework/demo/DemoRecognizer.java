package com.ubtrobot.mini.speech.framework.demo;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.util.Log;
import com.ubtechinc.mini.weinalib.TencentVadRecorder;
import com.ubtrobot.speech.AbstractRecognizer;
import com.ubtrobot.speech.AudioRecordListener;
import com.ubtrobot.speech.RecognitionOption;

import java.lang.reflect.Method;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

public class DemoRecognizer extends AbstractRecognizer {
  private static final String TAG = "SpeechDebug";
  private static final int SAMPLE_RATE = 16000;
  private static final int FRAME_MS = 60;
  private static final int FRAME_BYTES = SAMPLE_RATE * FRAME_MS / 1000 * 2; // 16-bit mono
  /**
   * Mic thật luôn có nhiễu nền (peak vài chục trở lên). Sau khi hệ thống phát MP3 44.1 kHz (vd. skill FART),
   * HAL AEC có thể trả toàn 0 mãi – im tuyệt đối quá lâu thì mở lại AudioRecord.
   */
  private static final int DEAD_MIC_PEAK = 8;
  private static final long DEAD_MIC_RESTART_MS = 1500;
  /** Lúc robot đang phát TTS, AEC có thể nén gần 0 hợp lệ — chờ lâu hơn mới coi là chết. */
  private static final long DEAD_MIC_RESTART_DURING_PLAYBACK_MS = 4000;
  private static final long DEAD_MIC_MIN_INTERVAL_MS = 2000;
  /** Restart liên tiếp mà mic vẫn 0 quá số lần này → giãn ra, tránh đập audioserver liên tục. */
  private static final int DEAD_MIC_FAST_RETRIES = 6;
  private static final long DEAD_MIC_SLOW_INTERVAL_MS = 10000;
  /** audioserver chết/đang khởi động lại → AudioRecord init lỗi; thử lại tới khi nó sống lại. */
  private static final int MIC_OPEN_MAX_RETRIES = 15;
  private static final long MIC_OPEN_RETRY_MS = 2000;
  /** AudioRecord.ERROR_DEAD_OBJECT (API 24) – audioserver đã chết. */
  private static final int READ_ERROR_DEAD_OBJECT = -6;

  private final TencentVadRecorder recorder;
  private volatile XiaozhiSessionApi xiaozhiSessionManager;
  /** Cùng session với OpusStreamPlayer (TTS) để AEC có reference signal – giống Xiaozhi_Android-main. 0 = mặc định. */
  private final int audioSessionId;
  private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
  private long lastLogMs = 0;

  private AudioRecord directRecord;
  private AcousticEchoCanceler aec;
  private NoiseSuppressor ns;
  private Thread directRecordThread;
  private final AtomicBoolean directRecordRunning = new AtomicBoolean(false);
  private volatile boolean loggedNoXiaozhiOnce = false;
  private volatile boolean loggedNoWakeFeederOnce = false;
  private volatile boolean kwsPausedForTalk = false;
  private long zeroFramesNotSent = 0;
  private final AtomicBoolean deadMicRestarting = new AtomicBoolean(false);
  private volatile long lastDeadMicRestartMs = 0;
  private volatile int deadMicRestartStreak = 0;
  private int micOpenFailures = 0;
  /** Cùng luồng PCM gửi vào wake word (hey mini) – đảm bảo audio đang gửi Xiaozhi cũng được nhận bởi Porcupine. */
  private WakeWordPcmFeeder wakeWordPcmFeeder;

  public void updateXiaozhiSession(XiaozhiSessionApi sessionManager) {
    this.xiaozhiSessionManager = sessionManager;
    loggedNoXiaozhiOnce = false;
    Log.i(TAG, "Voice session updated: " + (sessionManager != null ? sessionManager.getTransportLabel() : "NULL"));
  }

  public void setWakeWordPcmFeeder(WakeWordPcmFeeder feeder) {
    this.wakeWordPcmFeeder = feeder;
    Log.i(TAG, "[WakeWord] setWakeWordPcmFeeder: " + (feeder != null ? "OK (cùng PCM với Xiaozhi) – có thể hey mini" : "null – sẽ không thể hey mini"));
  }

  public DemoRecognizer(TencentVadRecorder recorder, XiaozhiSessionApi sessionManager) {
    this(recorder, sessionManager, 0);
  }

  public DemoRecognizer(TencentVadRecorder recorder, XiaozhiSessionApi sessionManager, int audioSessionId) {
    this.recorder = recorder;
    this.xiaozhiSessionManager = sessionManager;
    this.audioSessionId = audioSessionId;
    Log.i(TAG, "DemoRecognizer created, session=" + (sessionManager != null ? sessionManager.getTransportLabel() : "NULL"));
    recorder.registerRecordListener(new AudioRecordListener() {
      @Override public void onRecord(byte[] asrData, int length) {
        if (asrData == null || length <= 0) return;
        long now = System.currentTimeMillis();
        if (now - lastLogMs > 3000) {
          Log.d(TAG, "onRecord (WeiNa): mic received " + length + " bytes");
          lastLogMs = now;
        }
        buffer.write(asrData, 0, length);
        processFrames();
      }
    }, null, null);
  }

  private void processFrames() {
    byte[] data = buffer.toByteArray();
    int offset = 0;
    while (data.length - offset >= FRAME_BYTES) {
      byte[] frame = Arrays.copyOfRange(data, offset, offset + FRAME_BYTES);
      offset += FRAME_BYTES;
      sendFrameToXiaozhi(frame);
    }
    buffer.reset();
    if (data.length - offset > 0) {
      buffer.write(data, offset, data.length - offset);
    }
  }

  /**
   * User đang nói với server (PCM đi lên, robot không phát TTS/nhạc) → server tự STT, không cần KWS.
   * Robot đang nói vẫn feed KWS để gọi wake word ngắt lời được.
   */
  private boolean isUserTalkingToServer() {
    XiaozhiSessionApi session = xiaozhiSessionManager;
    return session != null && session.isAcceptingServerPcm() && !session.isPlaybackOrGreetingActive();
  }

  private void sendFrameToXiaozhi(byte[] frame) {
    if (wakeWordPcmFeeder != null) {
      boolean paused = isUserTalkingToServer();
      if (paused != kwsPausedForTalk) {
        kwsPausedForTalk = paused;
        Log.i(TAG, paused
            ? "[WakeWord] user đang nói với server → tạm dừng KWS (tiết CPU)"
            : "[WakeWord] hết lượt user nói (TTS / WS đóng) → bật lại KWS");
      }
      if (!paused) wakeWordPcmFeeder.feedPcmFrame(frame);
    } else {
      if (!loggedNoWakeFeederOnce) {
        loggedNoWakeFeederOnce = true;
        Log.w(TAG, "[WakeWord] feeder=NULL – PCM không feed vào sherpa KWS, không thể hey mini (cần setWakeWordPcmFeeder sau init)");
      }
    }
    if (xiaozhiSessionManager != null) {
      // Đang phát bình luận game trên loa → không gửi PCM (tránh AI nghe echo).
      try {
        if (com.ubtrobot.mini.speech.framework.demo.selfcontrol.SelfControlGameSpeak.isSpeaking()) {
          return;
        }
      } catch (Throwable ignored) {
      }
      // Mic kẹt trả toàn 0: gửi lên thì ASR server bịa câu ("Hẹn gặp lại ... video tiếp theo") → tưởng tạm biệt.
      if (peakAbs(frame, frame.length) <= DEAD_MIC_PEAK) {
        zeroFramesNotSent++;
        if (zeroFramesNotSent == 1 || zeroFramesNotSent % 50 == 0) {
          Log.w(TAG, "Mic trả toàn 0 – không gửi server (đã bỏ " + zeroFramesNotSent + " frame)");
        }
        return;
      }
      xiaozhiSessionManager.sendPcmFrameFromJava(frame);
    } else {
      if (!loggedNoXiaozhiOnce) {
        loggedNoXiaozhiOnce = true;
        Log.w(TAG, "PCM captured but XiaozhiSessionManager is null (no libapp.so) - not sending to server. Add libapp.so/Opus JNI to enable WebSocket + TTS.");
      }
    }
  }

  /** Bật mic ngay khi mở app để feed PCM vào wake word (hey mini) – gọi sau init. */
  public void startMicForWakeWord() {
    startDirectAudioRecord();
  }

  /** Start Android AudioRecord in app process; feed PCM to Xiaozhi when available (WeiNa often does not deliver). */
  private synchronized void startDirectAudioRecord() {
    if (directRecordRunning.getAndSet(true)) return;

    int bufSize = Math.max(FRAME_BYTES * 4, AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT));
    try {
      if (audioSessionId != 0) {
        AudioFormat format = new AudioFormat.Builder()
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build();
        AudioRecord.Builder recordBuilder = new AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(format)
            .setBufferSizeInBytes(bufSize);
        try {
          Method setSessionId = AudioRecord.Builder.class.getMethod("setSessionId", int.class);
          setSessionId.invoke(recordBuilder, audioSessionId);
        } catch (Exception e) {
          Log.w(TAG, "setSessionId not available (API < 25?): " + e.getMessage());
        }
        directRecord = recordBuilder.build();
      } else {
        directRecord = new AudioRecord(MediaRecorder.AudioSource.MIC, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize);
      }
      if (directRecord.getState() != AudioRecord.STATE_INITIALIZED) {
        Log.e(TAG, "AudioRecord not initialized (state=" + directRecord.getState() + "), mic may be in use by another process");
        abortDirectAudioRecordStart("init state=" + directRecord.getState());
        return;
      }
      if (AcousticEchoCanceler.isAvailable()) {
        aec = AcousticEchoCanceler.create(directRecord.getAudioSessionId());
        if (aec != null) {
          aec.setEnabled(true);
          Log.i(TAG, "AEC initialized (giảm echo khi TTS phát)");
        }
      } else {
        Log.w(TAG, "AEC not available on this device");
      }
      if (NoiseSuppressor.isAvailable()) {
        ns = NoiseSuppressor.create(directRecord.getAudioSessionId());
        if (ns != null) {
          ns.setEnabled(true);
          Log.i(TAG, "NoiseSuppressor initialized");
        }
      } else {
        Log.w(TAG, "NoiseSuppressor not available on this device");
      }
      directRecord.startRecording();
      if (directRecord.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
        Log.e(TAG, "AudioRecord startRecording không vào trạng thái RECORDING");
        abortDirectAudioRecordStart("startRecording");
        return;
      }
      micOpenFailures = 0;
      Log.i(TAG, "AudioRecord started (fallback mic), buffer=" + bufSize + (xiaozhiSessionManager != null ? ", will send to Xiaozhi" : ", Xiaozhi=null (no libapp.so)"));
    } catch (SecurityException e) {
      Log.e(TAG, "AudioRecord: no RECORD_AUDIO permission?", e);
      directRecordRunning.set(false);
      return;
    } catch (RuntimeException e) {
      Log.e(TAG, "AudioRecord start lỗi: " + e.getMessage(), e);
      abortDirectAudioRecordStart(e.getClass().getSimpleName());
      return;
    }

    directRecordThread = new Thread(() -> {
      byte[] readBuf = new byte[FRAME_BYTES];
      ByteArrayOutputStream pcmAlign = new ByteArrayOutputStream();
      long lastLogNs = System.currentTimeMillis();
      int framesSent = 0;
      int readCalls = 0;
      long silentSinceMs = 0;
      while (directRecordRunning.get() && directRecord != null) {
        int read = directRecord.read(readBuf, 0, readBuf.length);
        if (read < 0 && directRecordRunning.get()
            && (read == READ_ERROR_DEAD_OBJECT || read == AudioRecord.ERROR_INVALID_OPERATION || read == AudioRecord.ERROR_BAD_VALUE)) {
          Log.w(TAG, "AudioRecord.read lỗi " + read + " (audioserver chết?) → restart AudioRecord");
          requestMicRestart();
          break;
        }
        if (read <= 0) continue;
        readCalls++;
        long nowMs = System.currentTimeMillis();
        if (peakAbs(readBuf, read) > DEAD_MIC_PEAK) {
          silentSinceMs = 0;
          if (deadMicRestartStreak > 0) {
            Log.i(TAG, "Mic sống lại sau " + deadMicRestartStreak + " lần restart");
            deadMicRestartStreak = 0;
          }
        } else if (silentSinceMs == 0) {
          silentSinceMs = nowMs;
        } else {
          XiaozhiSessionApi session = xiaozhiSessionManager;
          boolean playing = session != null && session.isPlaybackOrGreetingActive();
          long deadAfterMs = playing ? DEAD_MIC_RESTART_DURING_PLAYBACK_MS : DEAD_MIC_RESTART_MS;
          long minIntervalMs = deadMicRestartStreak < DEAD_MIC_FAST_RETRIES
              ? DEAD_MIC_MIN_INTERVAL_MS : DEAD_MIC_SLOW_INTERVAL_MS;
          if (nowMs - silentSinceMs >= deadAfterMs
              && nowMs - lastDeadMicRestartMs >= minIntervalMs
              && !deadMicRestarting.get()) {
            lastDeadMicRestartMs = nowMs;
            deadMicRestartStreak++;
            Log.w(TAG, "Mic trả toàn 0 suốt " + (nowMs - silentSinceMs) + "ms (AEC/HAL kẹt sau khi phát âm thanh) → restart AudioRecord (lần "
                + deadMicRestartStreak + ")");
            requestMicRestart();
            break;
          }
        }
        pcmAlign.write(readBuf, 0, read);
        byte[] data = pcmAlign.toByteArray();
        int offset = 0;
        while (data.length - offset >= FRAME_BYTES) {
          byte[] frame = Arrays.copyOfRange(data, offset, offset + FRAME_BYTES);
          offset += FRAME_BYTES;
          sendFrameToXiaozhi(frame);
          framesSent++;
        }
        pcmAlign.reset();
        if (data.length - offset > 0) {
          pcmAlign.write(data, offset, data.length - offset);
        }
        long now = System.currentTimeMillis();
        if (now - lastLogNs > 10000) {
          String sendStatus;
          if (xiaozhiSessionManager == null) {
            sendStatus = ", NOT sending (no libapp.so - add lib to enable STT/TTS)";
          } else if (xiaozhiSessionManager.isAcceptingServerPcm()) {
            sendStatus = ", sending to server (Xiaozhi)";
          } else {
            sendStatus = ", mic local only (Xiaozhi chặn PCM – xem sendPcmFrameFromJava)";
          }
          Log.d(TAG, "onRecord (AudioRecord): reads=" + readCalls + ", framesSent=" + framesSent + ", lastRead=" + read + sendStatus);
          lastLogNs = now;
        }
      }
      Log.i(TAG, "AudioRecord thread exit, frames sent=" + framesSent);
    }, "XiaozhiMic");
    directRecordThread.start();
  }

  private static int peakAbs(byte[] pcm, int len) {
    int peak = 0;
    for (int i = 0; i + 1 < len; i += 2) {
      int s = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
      if (s < 0) s = -s;
      if (s > peak) peak = s;
    }
    return peak;
  }

  /** Restart trên thread riêng (thread đọc mic không tự join chính nó); bỏ qua nếu đang có restart. */
  private void requestMicRestart() {
    if (!deadMicRestarting.compareAndSet(false, true)) return;
    new Thread(() -> {
      try {
        restartDirectAudioRecord();
      } finally {
        deadMicRestarting.set(false);
      }
    }, "MicDeadRestart").start();
  }

  private void abortDirectAudioRecordStart(String reason) {
    releaseEffects();
    if (directRecord != null) {
      try {
        directRecord.release();
      } catch (Exception e) {
        Log.w(TAG, "AudioRecord release: " + e.getMessage());
      }
      directRecord = null;
    }
    directRecordRunning.set(false);
    scheduleMicOpenRetry(reason);
  }

  private void scheduleMicOpenRetry(String reason) {
    if (micOpenFailures >= MIC_OPEN_MAX_RETRIES) {
      Log.e(TAG, "Mở mic lỗi " + micOpenFailures + " lần (" + reason + ") – ngừng thử, chờ lần start kế tiếp");
      micOpenFailures = 0;
      return;
    }
    micOpenFailures++;
    Log.w(TAG, "Mở mic lỗi (" + reason + ") → thử lại lần " + micOpenFailures + "/" + MIC_OPEN_MAX_RETRIES + " sau " + MIC_OPEN_RETRY_MS + "ms");
    new Thread(() -> {
      try {
        Thread.sleep(MIC_OPEN_RETRY_MS);
      } catch (InterruptedException e) {
        return;
      }
      startDirectAudioRecord();
    }, "MicOpenRetry").start();
  }

  private void releaseEffects() {
    if (aec != null) {
      try {
        aec.setEnabled(false);
        aec.release();
      } catch (Exception e) {
        Log.w(TAG, "AEC release: " + e.getMessage());
      }
      aec = null;
    }
    if (ns != null) {
      try {
        ns.setEnabled(false);
        ns.release();
      } catch (Exception e) {
        Log.w(TAG, "NS release: " + e.getMessage());
      }
      ns = null;
    }
  }

  private synchronized void stopDirectAudioRecord() {
    directRecordRunning.set(false);
    AudioRecord record = directRecord;
    if (record != null) {
      try {
        record.stop();
      } catch (Exception e) {
        Log.w(TAG, "AudioRecord stop: " + e.getMessage());
      }
    }
    if (directRecordThread != null) {
      try {
        directRecordThread.join(500);
      } catch (InterruptedException ignored) { }
      directRecordThread = null;
    }
    // Chỉ gỡ AEC/NS khi capture đã dừng: HAL MTK vẫn gọi Effect_Process trên readThread → gỡ sớm làm audioserver SIGSEGV.
    releaseEffects();
    if (record != null) {
      try {
        record.release();
      } catch (Exception e) {
        Log.w(TAG, "AudioRecord release: " + e.getMessage());
      }
    }
    directRecord = null;
    Log.i(TAG, "AudioRecord stopped");
  }

  @Override protected void startRecognizing(RecognitionOption recognitionOption) {
    Log.i(TAG, "startRecognizing: Xiaozhi flow – chỉ directRecord, không WeiNa");
    startDirectAudioRecord();
    if (xiaozhiSessionManager != null) {
      if (xiaozhiSessionManager.wasWakeHandledRecently()) {
        Log.i(TAG, "startRecognizing: skip WS reopen (wake vừa xử lý bởi handleWakeup)");
      } else {
        xiaozhiSessionManager.onWakeOrResumeListening(false);
      }
    }
    // Không recorder.start() – tránh conflict, dùng directRecord thuần như Xiaozhi_Android
  }

  @Override protected void stopRecognizing() {
    Log.i(TAG, "stopRecognizing: directRecord giữ chạy (như Xiaozhi liên tục)");
    recorder.stop();
    // Không stopDirectAudioRecord – chạy liên tục
  }

  /** Gọi ngay khi phát hiện hey mini – dừng loa trước, ưu tiên hàng đầu. */
  public void forceStopForHeyMini() {
    Log.i(TAG, "[WakeWord] forceStopForHeyMini() – dừng phát + set flags");
    if (xiaozhiSessionManager != null) {
      xiaozhiSessionManager.forceStopPlaybackForHeyMini();
    } else {
      Log.w(TAG, "[WakeWord] forceStopForHeyMini: xiaozhiSessionManager=null");
    }
  }

  /** Call this after wake-up when framework does not start recognition (e.g. event subscribers empty). */
  public void startRecognitionAfterWakeup() {
    startRecognitionAfterWakeup(false);
  }

  /** @param forceReconnect true khi chạm đầu – bỏ qua debounce nếu WS đã đóng. */
  public void startRecognitionAfterWakeup(boolean forceReconnect) {
    Log.i(TAG, "[WakeWord] startRecognitionAfterWakeup(forceReconnect=" + forceReconnect + ") → onWakeOrResumeListening");
    startDirectAudioRecord();
    if (xiaozhiSessionManager != null) {
      xiaozhiSessionManager.onWakeOrResumeListening(forceReconnect);
    }
  }

  /**
   * Sau khi TTS stop và đã reconnect + send listen – chỉ đảm bảo mic (directRecord) chạy,
   * KHÔNG gọi onNewConversationTurn() để tránh đóng WebSocket vừa mở. Hey mini / head-touch
   * vẫn sẽ gọi startRecognitionAfterWakeup() → full onNewConversationTurn() khi cần.
   */
  /** Sau dance/TTS/ting: stop + start lại AudioRecord (AEC/mic bị motor loa làm lệch). */
  public synchronized void restartDirectAudioRecord() {
    Log.i(TAG, "restartDirectAudioRecord: stop + start AudioRecord (reset mic sau dance/TTS)");
    stopDirectAudioRecord();
    directRecordRunning.set(false);
    buffer.reset();
    startDirectAudioRecord();
  }

  /**
   * Sau TTS Direct AI (Gemini/OpenAI): chỉ đảm bảo mic đang chạy — không stop+start
   * (restart mỗi câu → HAL mic = 0 → STT rác → TTS dồn dập).
   */
  public void ensureMicRunningAfterTts() {
    if (directRecordRunning.get() && directRecord != null) {
      Log.i(TAG, "ensureMicRunningAfterTts: mic đang chạy — bỏ qua restart");
      return;
    }
    Log.i(TAG, "ensureMicRunningAfterTts: mic tắt → start");
    startDirectAudioRecord();
  }

  public void startRecognizingAfterTtsReconnect() {
    Log.i(TAG, "startRecognizingAfterTtsReconnect: restart directRecord, giữ nguyên WS");
    restartDirectAudioRecord();
  }

  /** Direct AI: soft resume (không tear-down AudioRecord). */
  public void startRecognizingAfterDirectAiTts() {
    ensureMicRunningAfterTts();
  }
}

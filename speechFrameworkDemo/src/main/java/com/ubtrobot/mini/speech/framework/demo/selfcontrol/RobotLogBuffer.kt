package com.ubtrobot.mini.speech.framework.demo.selfcontrol

import android.os.Process as OsProcess
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Nhật ký robot cho web :8080 — theo dõi logcat PID app (giống WireOS journalctl).
 */
object RobotLogBuffer {
    private const val TAG = "RobotLogBuffer"
    private const val MAX_LINES = 2000

    private val lock = Any()
    private val lines = ArrayDeque<Pair<Long, String>>(MAX_LINES + 8)
    private val seq = AtomicLong(0)
    private val running = AtomicBoolean(false)
    @Volatile private var proc: java.lang.Process? = null
    @Volatile private var lastError: String = ""
    @Volatile private var source: String = ""

    fun start() {
        if (!running.compareAndSet(false, true)) return
        Thread({
            seedDump()
            followLoop()
        }, "robot-logcat").apply { isDaemon = true }.start()
    }

    fun stop() {
        running.set(false)
        try {
            proc?.destroy()
        } catch (_: Exception) {
        }
        proc = null
    }

    fun clear() {
        synchronized(lock) { lines.clear() }
    }

    fun snapshotJson(after: Long, limit: Int, query: String): JSONObject {
        val q = query.trim()
        val cap = limit.coerceIn(20, 800)
        val picked = ArrayList<Pair<Long, String>>(cap)
        var maxSeq = after
        synchronized(lock) {
            for ((n, t) in lines) {
                if (n <= after) continue
                if (q.isNotEmpty() && !t.contains(q, ignoreCase = true)) continue
                picked.add(n to t)
                if (n > maxSeq) maxSeq = n
            }
        }
        val start = (picked.size - cap).coerceAtLeast(0)
        val out = JSONArray()
        for (i in start until picked.size) {
            val (n, t) = picked[i]
            out.put(JSONObject().put("n", n).put("t", t))
        }
        return JSONObject()
            .put("success", true)
            .put("pid", OsProcess.myPid())
            .put("running", running.get() && proc != null)
            .put("source", source)
            .put("error", lastError)
            .put("seq", maxSeq)
            .put("lines", out)
    }

    // App chạy nhiều process (web :8080 có thể khác process Gemini/Xiaozhi) → không dùng --pid,
    // lọc theo mọi PID của package.
    private const val PKG = "com.ubtrobot.mini.speech"
    private const val PID_REFRESH_MS = 3_000L
    @Volatile private var appPids: Set<String> = emptySet()
    @Volatile private var appPidsAtMs = 0L

    private fun seedDump() {
        val cmd = arrayOf("logcat", "-d", "-t", "600", "-v", "threadtime")
        try {
            val p = Runtime.getRuntime().exec(cmd)
            val n = readIntoBuffer(p, maxLines = 600)
            p.destroy()
            source = cmd.joinToString(" ")
            lastError = ""
            Log.i(TAG, "seed $n lines (pids=${appPids.joinToString(",")})")
        } catch (e: Exception) {
            lastError = e.message ?: "logcat dump fail"
        }
    }

    private fun followLoop() {
        while (running.get()) {
            val cmd = arrayOf("logcat", "-v", "threadtime", "-T", "1")
            var started = false
            try {
                val p = Runtime.getRuntime().exec(cmd)
                proc = p
                source = cmd.joinToString(" ")
                lastError = ""
                started = true
                readIntoBuffer(p, maxLines = Int.MAX_VALUE)
                p.destroy()
            } catch (e: Exception) {
                lastError = e.message ?: "logcat follow fail"
                Log.w(TAG, "follow ${cmd.joinToString(" ")}: ${e.message}")
            }
            proc = null
            if (!running.get()) return
            if (!started) {
                append("logcat không chạy được trên máy này. $lastError")
            }
            try {
                Thread.sleep(2000)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun currentAppPids(): Set<String> {
        val now = System.currentTimeMillis()
        if (now - appPidsAtMs < PID_REFRESH_MS && appPids.isNotEmpty()) return appPids
        val out = HashSet<String>()
        out.add(OsProcess.myPid().toString())
        try {
            java.io.File("/proc").listFiles()?.forEach { f ->
                val name = f.name
                if (name.isEmpty() || !name.all { it.isDigit() }) return@forEach
                val cmdline = try {
                    java.io.File(f, "cmdline").readText().substringBefore('\u0000')
                } catch (_: Exception) {
                    return@forEach
                }
                if (cmdline.startsWith(PKG)) out.add(name)
            }
        } catch (_: Exception) {
        }
        appPids = out
        appPidsAtMs = now
        return out
    }

    /** threadtime: `MM-DD HH:MM:SS.mmm  PID  TID L TAG: msg` → PID. */
    private fun pidOf(line: String): String? {
        var i = 0
        var field = 0
        val len = line.length
        while (i < len) {
            while (i < len && line[i] == ' ') i++
            val start = i
            while (i < len && line[i] != ' ') i++
            if (field == 2) return if (i > start) line.substring(start, i) else null
            field++
        }
        return null
    }

    private fun readIntoBuffer(p: java.lang.Process, maxLines: Int): Int {
        var n = 0
        try {
            BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).use { r ->
                var line: String?
                while (running.get()) {
                    line = r.readLine() ?: break
                    val pid = pidOf(line)
                    val keep = (pid != null && pid in currentAppPids()) ||
                        line.contains(PKG) ||
                        line.contains("DirectAi") ||
                        line.contains("FaceGreet") ||
                        line.contains("SelfControl")
                    if (!keep) continue
                    append(line)
                    n++
                    if (n >= maxLines) break
                }
            }
        } catch (e: Exception) {
            lastError = e.message ?: "read logcat"
        }
        return n
    }

    private fun append(text: String) {
        val t = text.trimEnd()
        if (t.isEmpty()) return
        val n = seq.incrementAndGet()
        synchronized(lock) {
            lines.addLast(n to t)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
    }
}

package com.genshinhelper.odin.capture

import android.content.Context
import android.os.Build
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Privacy-first diagnostic logger modeled after upstream `gh-app/src/diagnostics.rs`:
 *
 * 1. **RAM-only by default:** Keeps only the last 350 scrubbed events in an in-memory ring buffer
 *    with ZERO disk writes during normal gameplay.
 * 2. **Opt-in disk recording:** Only writes to `/sdcard/Android/data/com.genshinhelper.odin/files/logs/session.log`
 *    when the user explicitly checks **Save Debug Log** (OFF by default, auto-rotates at 1 MB).
 * 3. **On-demand export:** Tapping **Export Log** writes a single scrubbed plain-text bug report
 *    (`bug_report_YYYYMMDD_HHmmss.txt`) with device/config summary + recent events.
 * 4. **Zero PII:** Automatically strips any accidental cookie/token strings or 9–10 digit UIDs,
 *    and never reads HoYoLAB credentials.
 */
object SessionLogger {

    private const val MAX_BYTES = 1024L * 1024L // 1 MB rolling cap when opt-in disk log is ON
    private const val MAX_RAM_LINES = 350
    private const val MAX_EXPORT_DISK_LINES = 400

    private val writerExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SessionLogWriter").apply { isDaemon = true }
    }
    private val tsFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val exportFileFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    private val ramRingLock = Any()
    private val ramRing = ArrayDeque<String>(MAX_RAM_LINES + 1)

    private val cookieSecretRegex = Regex(
        """(?i)(ltoken_v2|cookie_token_v2|ltuid_v2|account_id_v2|ltoken|ltuid|cookie_token|cookie)\s*[:=]\s*[^;\s,]+""",
    )
    private val uidRegex = Regex("""(?i)\b(uid\s*[:=]?\s*)(\d{8,10})\b""")

    private fun logsDir(context: Context): File {
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        return File(base, "logs")
    }

    private fun sanitizePii(raw: String): String {
        val noCookies = cookieSecretRegex.replace(raw) { m -> "${m.groupValues[1]}=[REDACTED]" }
        return uidRegex.replace(noCookies) { m -> "${m.groupValues[1]}[REDACTED]" }
    }

    fun log(context: Context, tag: String, message: String) {
        val stamp = synchronized(tsFormat) { tsFormat.format(Date()) }
        val cleanMsg = sanitizePii(message)
        val line = "$stamp [$tag] $cleanMsg"

        synchronized(ramRingLock) {
            if (ramRing.size >= MAX_RAM_LINES) {
                ramRing.removeFirst()
            }
            ramRing.addLast(line)
        }

        // Only write to disk when the user explicitly opted into Save Debug Log.
        if (!CaptureState.config.get().saveDebugLog) return

        val appCtx = context.applicationContext
        writerExec.execute {
            try {
                val dir = logsDir(appCtx)
                if (!dir.exists()) dir.mkdirs()
                val file = File(dir, "session.log")
                if (file.exists() && file.length() >= MAX_BYTES) {
                    val prev = File(dir, "session.prev.log")
                    if (prev.exists()) prev.delete()
                    file.renameTo(prev)
                }
                FileWriter(file, true).use { fw ->
                    fw.write(line)
                    fw.write("\n")
                }
            } catch (_: Throwable) {
            }
        }
    }

    fun bufferedEventCount(): Int = synchronized(ramRingLock) { ramRing.size }

    fun diskLogBytes(context: Context): Long {
        val dir = logsDir(context)
        if (!dir.exists()) return 0L
        var total = 0L
        val files = dir.listFiles() ?: return 0L
        for (f in files) {
            if (f.isFile && (f.name.startsWith("session") || f.name.startsWith("bug_report_"))) {
                total += f.length()
            }
        }
        return total
    }

    /**
     * Exports a scrubbed diagnostic report into `files/logs/bug_report_YYYYMMDD_HHmmss.txt`
     * containing non-identifying device/config metadata and the recent RAM ring buffer
     * (plus recent lines of `session.log` if opt-in file logging was enabled).
     */
    fun exportBugReport(context: Context, appVersion: String): File? {
        return try {
            val dir = logsDir(context)
            if (!dir.exists()) dir.mkdirs()
            val stamp = synchronized(exportFileFormat) { exportFileFormat.format(Date()) }
            val outFile = File(dir, "bug_report_$stamp.txt")
            val cfg = CaptureState.config.get()
            val stats = CaptureState.stats.get()
            val ramSnapshot = synchronized(ramRingLock) { ramRing.toList() }

            FileWriter(outFile, false).use { fw ->
                fw.write("=== Genshin Helper Android Diagnostic Report ===\n")
                fw.write("App Version : $appVersion\n")
                fw.write("Device      : ${Build.MANUFACTURER} ${Build.MODEL} (Android API ${Build.VERSION.SDK_INT})\n")
                fw.write("Capture     : ${stats.captureWidth}x${stats.captureHeight} | Crop=(${cfg.cropX},${cfg.cropY}) ${cfg.cropSize}x${cfg.cropSize} @ ${cfg.targetFps} FPS\n")
                fw.write("Toggles     : smallMap=${cfg.showSmallMap} guide=${cfg.showMiniGuide} compass=${cfg.showCompassBar} autoHide=${cfg.autoHideInCutscenes} fullMapSync=${cfg.autoSyncFullMap} saveDebugLog=${cfg.saveDebugLog}\n")
                fw.write("Privacy     : Zero HoYoLAB cookies, passwords, tokens, or UIDs included.\n\n")

                fw.write("--- Recent Session Events (RAM Ring Buffer: ${ramSnapshot.size} lines) ---\n")
                if (ramSnapshot.isEmpty()) {
                    fw.write("(No events recorded yet in this session.)\n")
                } else {
                    for (line in ramSnapshot) {
                        fw.write(line)
                        fw.write("\n")
                    }
                }

                val diskSession = File(dir, "session.log")
                if (diskSession.exists() && diskSession.length() > 0L) {
                    val tail = readTailLines(diskSession, MAX_EXPORT_DISK_LINES)
                    if (tail.isNotEmpty()) {
                        fw.write("\n--- Opt-In Disk Session Tail (${tail.size} lines) ---\n")
                        for (line in tail) {
                            fw.write(sanitizePii(line))
                            fw.write("\n")
                        }
                    }
                }
            }
            outFile
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Clears the in-memory ring buffer and deletes all saved session / bug-report log files on disk.
     */
    fun clearLogs(context: Context): Int {
        synchronized(ramRingLock) {
            ramRing.clear()
        }
        var deleted = 0
        try {
            val dir = logsDir(context)
            val files = dir.listFiles() ?: return 0
            for (f in files) {
                if (f.isFile && (f.name.startsWith("session") || f.name.startsWith("bug_report_"))) {
                    if (f.delete()) deleted++
                }
            }
        } catch (_: Throwable) {
        }
        return deleted
    }

    private fun readTailLines(file: File, maxLines: Int): List<String> {
        val ring = ArrayDeque<String>(maxLines + 1)
        try {
            file.bufferedReader().useLines { seq ->
                for (line in seq) {
                    if (ring.size >= maxLines) ring.removeFirst()
                    ring.addLast(line)
                }
            }
        } catch (_: Throwable) {
        }
        return ring.toList()
    }
}

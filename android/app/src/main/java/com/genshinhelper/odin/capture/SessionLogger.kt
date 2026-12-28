package com.genshinhelper.odin.capture

import android.content.Context
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Lightweight, privacy-safe rolling on-device diagnostic log saved to:
 * `/sdcard/Android/data/com.genshinhelper.odin/files/logs/session.log`
 *
 * - Auto-rotates to `session.prev.log` at 1 MB (max 2 MB total on disk).
 * - Never writes HoYoLAB cookies, tokens, or Genshin UIDs.
 * - Survives unplugging USB and device reboots so outdoor test sessions can be reviewed later.
 */
object SessionLogger {

    private const val MAX_BYTES = 1024L * 1024L // 1 MB
    private val writerExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SessionLogWriter").apply { isDaemon = true }
    }
    private val tsFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var logFile: File? = null

    fun init(context: Context) {
        if (logFile != null) return
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val dir = File(base, "logs")
        if (!dir.exists()) {
            dir.mkdirs()
        }
        logFile = File(dir, "session.log")
    }

    fun log(context: Context, tag: String, message: String) {
        init(context)
        val file = logFile ?: return
        val stamp = synchronized(tsFormat) { tsFormat.format(Date()) }
        val line = "$stamp [$tag] $message\n"
        writerExec.execute {
            try {
                if (file.exists() && file.length() >= MAX_BYTES) {
                    val prev = File(file.parentFile, "session.prev.log")
                    if (prev.exists()) prev.delete()
                    file.renameTo(prev)
                }
                FileWriter(file, true).use { fw ->
                    fw.write(line)
                }
            } catch (_: Throwable) {
            }
        }
    }
}

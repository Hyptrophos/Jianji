package com.jianji.ledger.capture

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pure RAM-only ring buffer for on-device auto-capture troubleshooting.
 * Never persisted to disk, SQLite, SharedPreferences, or Logcat.
 */
object CaptureDiagnostics {

    private const val MAX_ENTRIES = 15
    private val lock = Any()
    private val entries = ArrayDeque<String>(MAX_ENTRIES)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.CHINA)

    fun record(channel: String, message: String) {
        val stamp = synchronized(lock) { timeFmt.format(Date()) }
        val line = "[$stamp] [$channel] $message"
        synchronized(lock) {
            if (entries.size >= MAX_ENTRIES) {
                entries.removeFirst()
            }
            entries.addLast(line)
        }
    }

    fun snapshot(): List<String> = synchronized(lock) {
        entries.toList()
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }
}

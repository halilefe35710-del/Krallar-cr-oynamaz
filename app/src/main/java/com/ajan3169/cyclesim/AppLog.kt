package com.ajan3169.cyclesim

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

fun interface LogListener {
    fun onLogChanged()
}

/** Thread-safe timestamped in-memory log shown in MainActivity and mirrored to Logcat. */
object AppLog {
    private const val MAX_LINES = 400
    private val lines = ArrayDeque<String>()
    private val listeners = CopyOnWriteArrayList<LogListener>()
    private val formatter = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun addListener(listener: LogListener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: LogListener) {
        listeners.remove(listener)
    }

    fun i(tag: String, message: String) = add('I', tag, message, null)

    fun w(tag: String, message: String) = add('W', tag, message, null)

    fun e(tag: String, message: String, error: Throwable? = null) = add('E', tag, message, error)

    private fun add(level: Char, tag: String, message: String, error: Throwable?) {
        val line = synchronized(lines) {
            val suffix = if (error != null) " (" + error.javaClass.simpleName + ": " + error.message + ")" else ""
            val text = formatter.format(Date()) + " " + level + "/" + tag + ": " + message + suffix
            lines.addLast(text)
            while (lines.size > MAX_LINES) lines.removeFirst()
            text
        }
        when (level) {
            'E' -> Log.e(tag, line, error)
            'W' -> Log.w(tag, line)
            else -> Log.i(tag, line)
        }
        for (l in listeners) l.onLogChanged()
    }

    fun snapshot(limit: Int): String {
        return synchronized(lines) { lines.toList().takeLast(limit).joinToString("\n") }
    }

    fun clear() {
        synchronized(lines) { lines.clear() }
        for (l in listeners) l.onLogChanged()
    }
}

/** Latest live analysis text for the app screen and the floating overlay. */
object LiveStatus {
    @Volatile
    var text: String = "Idle. Press Start once permissions are ready."
        private set

    @Volatile
    var shortText: String = "idle"
        private set

    private val listeners = CopyOnWriteArrayList<LogListener>()

    fun addListener(listener: LogListener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: LogListener) {
        listeners.remove(listener)
    }

    fun update(full: String, short: String) {
        text = full
        shortText = short
        for (l in listeners) l.onLogChanged()
    }
}

package moe.desupon.platform.log

import android.util.Log

/** Stable app log levels; the Go bridge translates Mihomo log levels into these values. */
enum class CoreLogLevel(val core: Int, val androidPriority: Int) {
    PANIC(0, Log.ASSERT),
    FATAL(1, Log.ASSERT),
    ERROR(2, Log.ERROR),
    WARN(3, Log.WARN),
    NOTICE(4, Log.INFO),
    INFO(5, Log.INFO),
    DEBUG(6, Log.DEBUG),
    TRACE(7, Log.VERBOSE),
    OFF(-1, Log.ASSERT),
    ;

    companion object {
        fun fromCore(level: Int): CoreLogLevel = when {
            level == OFF.core -> OFF
            level <= 0 -> PANIC
            level >= TRACE.core -> TRACE
            else -> entries[level]
        }
    }
}

/** [message] is already masked. */
data class CoreLogEntry(val level: CoreLogLevel, val message: String, val atMs: Long? = null)

/** Core lines for the platform come with ANSI colours and a `LEVEL[seconds] ` prefix; the level travels separately. */
internal object CoreLogText {
    private val ansi = Regex("\u001B\\[[0-9;]*m")
    private val prefix = Regex("^(?:PANIC|FATAL|ERROR|WARN|NOTICE|INFO|DEBUG|TRACE)\\[\\d+] ")

    fun clean(raw: String?): String = Redactor.mask(prefix.replaceFirst(ansi.replace(raw.orEmpty(), ""), ""))
}

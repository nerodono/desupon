package moe.desupon.platform.log

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import org.json.JSONArray

/** Drains the bounded native journal only while a service is attached and logging is enabled. */
internal class CoreLogPump(private val scope: CoroutineScope) {
    private val output = MutableSharedFlow<CoreLogEntry>(extraBufferCapacity = 512, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val logs = output.asSharedFlow()
    private var drain: (() -> String)? = null
    private var enabled = false
    private var job: Job? = null

    @Synchronized
    fun attach(reader: () -> String) {
        detach()
        drain = reader
        start()
    }

    @Synchronized
    fun setEnabled(value: Boolean) {
        if (enabled == value) return
        enabled = value
        if (value) {
            start()
        } else {
            job?.cancel()
            job = null
            // Flush pending lines once; no polling or buffered lines survive disabling.
            poll()
        }
    }

    @Synchronized
    fun detach() {
        job?.cancel()
        job = null
        poll()
        drain = null
    }

    private fun start() {
        if (!enabled || drain == null || job != null) return
        job = scope.launch {
            while (true) {
                delay(250)
                synchronized(this@CoreLogPump) { if (enabled) poll() }
            }
        }
    }

    private fun poll() {
        val read = drain ?: return
        // A service can disappear during shutdown; a missed drain must not break VPN teardown.
        runCatching { decode(read()).forEach(output::tryEmit) }
    }

    internal companion object {
        fun decode(json: String): List<CoreLogEntry> {
            val lines = JSONArray(json)
            return (0 until lines.length()).map { index ->
                val line = lines.getJSONObject(index)
                CoreLogEntry(
                    level = CoreLogLevel.fromCore(line.getInt("level")),
                    message = CoreLogText.clean(line.getString("message")),
                    atMs = line.getLong("atMs"),
                )
            }
        }
    }
}

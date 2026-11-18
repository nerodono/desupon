package moe.desupon.platform.libbox

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import moe.desupon.brain.port.LibboxControl
import moe.desupon.model.routing.AppSplit
import moe.desupon.model.status.ConnInfo
import moe.desupon.model.status.GroupInfo
import moe.desupon.model.status.TrafficStatus
import moe.desupon.platform.log.CoreException
import moe.desupon.platform.log.CoreLogEntry

/** Native calls of [LibboxCommand]; a seam so its sequencing runs without the core library. */
internal interface CoreGateway {
    fun onAttachChanged(listener: (Boolean) -> Unit)

    fun startOrReload(configJson: String, overrides: PackageOverrides)

    fun select(group: String, tag: String)

    fun closeConnections()

    fun resetNetwork()

    fun resetOutbound(tag: String)

    fun closeService()

    /** A client for status, group and connection snapshots. */
    fun newClient(handler: CoreClientHandler): CoreClient
}

internal interface CoreClient {
    /** Blocks until the streams are open; reconnecting cancels the previous streams. */
    fun connect()

    fun disconnect()
}

/** Callbacks of the app-owned in-process polling client; no listening socket is needed. */
internal interface CoreClientHandler {
    fun disconnected()
    fun writeSnapshot(snapshot: CoreSnapshot) {}
}

internal class RuntimeGateway(private val app: Context, private val runtime: CoreRuntime) : CoreGateway {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onAttachChanged(listener: (Boolean) -> Unit) = runtime.onAttachChanged(listener)

    override fun startOrReload(configJson: String, overrides: PackageOverrides) {
        try {
            runtime.startOrReload(configJson, overrides)
        } finally {
            LibboxSetup.dropConfigSnapshot(app)
        }
    }

    override fun select(group: String, tag: String) = runtime.requireEngine().select(group, tag)
    override fun closeConnections() = runtime.requireEngine().closeConnections()
    override fun resetNetwork() = runtime.resetNetwork()
    override fun resetOutbound(tag: String) = runtime.requireEngine().resetOutbound(tag)
    override fun closeService() = runtime.closeService()

    override fun newClient(handler: CoreClientHandler): CoreClient = object : CoreClient {
        private val engine = runtime.requireEngine()
        private var job: Job? = null
        private var closed = false

        private fun poll() {
            handler.writeSnapshot(CoreSnapshot.parse(engine.snapshot()))
        }

        override fun connect() {
            synchronized(this) { if (closed) return }
            poll()
            synchronized(this) {
                if (closed) return
                job = scope.launch {
                    while (true) {
                        delay(1_000)
                        try {
                            poll()
                        } catch (_: Exception) {
                            handler.disconnected()
                            return@launch
                        }
                    }
                }
            }
        }

        override fun disconnect() {
            synchronized(this) {
                closed = true
                job?.cancel()
                job = null
            }
        }
    }
}

/** [LibboxControl] over embedded Mihomo; snapshots are sampled only while the app consumes them. */
class LibboxCommand internal constructor(
    private val core: CoreGateway,
    private val ownPackage: String,
    private val io: CoroutineDispatcher,
    private val dialWaitMs: Long = DIAL_WAIT_MS,
    /** Independent of connection snapshots; supplied by the runtime's log pump. */
    val logs: SharedFlow<CoreLogEntry> = MutableSharedFlow<CoreLogEntry>().asSharedFlow(),
) : LibboxControl {
    constructor(
        context: Context,
        runtime: CoreRuntime,
        ownPackage: String = context.packageName,
        io: CoroutineDispatcher = Dispatchers.IO,
    ) : this(RuntimeGateway(context.applicationContext, runtime), ownPackage, io, logs = runtime.logs)

    private val scope = CoroutineScope(SupervisorJob() + io)

    private val _groups = MutableStateFlow<List<GroupInfo>>(emptyList())
    private val _status = MutableStateFlow(TrafficStatus(0, 0, 0, 0, 0, 0))
    private val _allConnections = MutableStateFlow<List<ConnInfo>>(emptyList())

    override val groups: Flow<List<GroupInfo>> = observed(_groups)
    override val status: Flow<TrafficStatus> = observed(_status)

    /** Connections whose chain passes the `proxy` selector; direct traffic is left out. */
    override val connections: Flow<List<ConnInfo>> = observed(_allConnections).map { it.proxied() }

    /** Proxied traffic per final outbound. */
    val proxyTraffic: Flow<Map<String, OutboundTraffic>> = observed(_allConnections).map { it.trafficByOutbound() }

    private val table = ConnectionTable()

    // Guarded by streams. Reader accounting starts and stops the shared native snapshot sampler.
    private var serviceRunning = false
    private var streamReaders = 0

    // Status, group and connection snapshots belong to one running config and run only while someone consumes them.
    private val streams = Link { generation -> StreamHandler(generation) }

    init {
        core.onAttachChanged { attached ->
            if (!attached) {
                disconnectClient()
            }
        }
    }

    /** Returns once any requested streams of the new service are open, or after [dialWaitMs] without them. */
    override suspend fun reload(configJson: String, apps: AppSplit) {
        // Retire callbacks from the previous configuration before replacing it.
        disconnectClient()
        onCore { core.startOrReload(configJson, PackageOverrides.of(apps, ownPackage)) }
        val dial = synchronized(streams) {
            serviceRunning = true
            if (streamReaders > 0) streams.open() else null
        }
        if (dial != null) withTimeoutOrNull(dialWaitMs) { dial.join() }
    }

    override suspend fun select(group: String, tag: String) = onCore { core.select(group, tag) }

    override suspend fun closeConnections() = onCore { core.closeConnections() }

    override suspend fun resetNetwork() = onCore { core.resetNetwork() }

    override suspend fun resetOutbound(tag: String) = onCore { core.resetOutbound(tag) }

    override suspend fun stop() = withContext(io) {
        disconnectClient()
        core.closeService()
    }

    private suspend fun onCore(block: () -> Unit) = withContext(io) {
        try {
            block()
        } catch (e: Exception) {
            throw CoreException.from(e)
        }
    }

    /** Closing the last reader stops native polling as well as Kotlin collection, including while the screen is off. */
    private fun <T> observed(source: Flow<T>): Flow<T> = flow {
        try {
            synchronized(streams) {
                streamReaders++
                if (serviceRunning && !streams.isOpen) streams.open()
            }
            emitAll(source)
        } finally {
            synchronized(streams) {
                streamReaders--
                if (streamReaders == 0) clearStreams()
            }
        }
    }

    private fun disconnectClient() = synchronized(streams) {
        serviceRunning = false
        clearStreams()
    }

    /** Called under streams; reopening receives fresh status and a full connection snapshot from the core. */
    private fun clearStreams() {
        streams.close()
        _groups.value = emptyList()
        _status.value = TrafficStatus(0, 0, 0, 0, 0, 0)
        synchronized(table) { _allConnections.value = table.apply(true, emptyList(), System.currentTimeMillis()) }
    }

    /** One sampler and its retry loop; every open makes a new client, so callbacks of replaced ones are told apart by generation. */
    private inner class Link(private val handler: (generation: Int) -> CoreClientHandler) {
        private var client: CoreClient? = null
        private var job: Job? = null
        private var generation = 0
        private var failures = 0

        val isOpen: Boolean get() = synchronized(this) { client != null }

        fun isCurrent(generation: Int): Boolean = synchronized(this) { generation == this.generation && client != null }

        /** The job completes once the new client has connected. */
        fun open(): Job = synchronized(this) {
            failures = 0
            replace(0)
        }

        /** The current client lost a stream: a new client, after a delay that grows while this keeps happening. */
        fun redial(generation: Int) {
            synchronized(this) {
                if (!isCurrent(generation)) return
                failures++
                replace((RETRY_BASE_MS shl (failures - 1).coerceAtMost(RETRY_DOUBLINGS)).coerceAtMost(RETRY_MAX_MS))
            }
        }

        fun close() {
            val old = synchronized(this) {
                generation++
                job?.cancel()
                job = null
                client.also { client = null }
            }
            old?.let { scope.launch { runCatching { it.disconnect() } } }
        }

        private fun replace(delayMs: Long): Job {
            val old = client
            val next = ++generation
            job?.cancel()
            val c = core.newClient(handler(next))
            client = c
            old?.let { scope.launch { runCatching { it.disconnect() } } }
            return scope.launch { dial(next, c, delayMs) }.also { job = it }
        }

        private suspend fun dial(generation: Int, c: CoreClient, initialDelayMs: Long) {
            var wait = initialDelayMs
            while (true) {
                if (wait > 0) delay(wait)
                if (!isCurrent(generation)) return
                val connected = runCatching { c.connect() }
                // A close can win between the generation check and this blocking native call. Disconnect again
                // after it returns so a retired client cannot leave polling streams running without readers.
                if (!isCurrent(generation)) {
                    runCatching { c.disconnect() }
                    return
                }
                if (connected.isSuccess) return
                wait = (wait * 2).coerceIn(RETRY_BASE_MS, RETRY_MAX_MS)
            }
        }
    }

    private inner class StreamHandler(private val generation: Int) : CoreClientHandler {
        override fun disconnected() {
            if (!streams.isCurrent(generation)) return
            streams.redial(generation)
        }

        override fun writeSnapshot(snapshot: CoreSnapshot) {
            synchronized(streams) {
                if (!streams.isCurrent(generation)) return
                _status.value = snapshot.status
                _groups.value = snapshot.groups
                synchronized(table) {
                    _allConnections.value = table.snapshot(snapshot.connections, System.currentTimeMillis())
                }
            }
        }
    }

    private companion object {
        const val DIAL_WAIT_MS = 3_000L
        const val RETRY_BASE_MS = 500L
        const val RETRY_MAX_MS = 5_000L
        const val RETRY_DOUBLINGS = 4
    }
}

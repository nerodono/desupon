package moe.desupon.platform.libbox

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import moe.desupon.core.bridge.Bridge
import moe.desupon.core.bridge.Engine
import moe.desupon.platform.iface.CorePlatform
import moe.desupon.platform.iface.VpnHost
import moe.desupon.platform.log.CoreException
import moe.desupon.platform.log.CoreLogLevel
import moe.desupon.platform.log.CoreLogPump
import moe.desupon.platform.net.NetworkObserver
import moe.desupon.platform.net.UnderlyingNetwork

/** One embedded Mihomo engine for the lifetime of the Android VPN service. */
class CoreRuntime(context: Context, val observer: NetworkObserver) {
    private val app = context.applicationContext
    private val logPump = CoreLogPump(CoroutineScope(SupervisorJob() + Dispatchers.IO))
    val logs = logPump.logs
    private var logLevel = CoreLogLevel.OFF
    private var logBridgeReady = false

    @Synchronized
    fun setLogLevel(level: CoreLogLevel) {
        logLevel = level
        if (logBridgeReady) Bridge.setPlatformLogLevel(level.core)
        logPump.setEnabled(level != CoreLogLevel.OFF)
    }

    private class Attached(val host: VpnHost, val platform: CorePlatform, val engine: Engine) {
        val tunnel = TunSession(Bridge::checkConfig, platform::openTun, engine::start, engine::stop, platform::closeTun)
        private var dnsCsv: String? = null

        @Synchronized
        fun refreshDNS(network: UnderlyingNetwork?) {
            val next = network?.dnsServers.orEmpty().joinToString(",")
            if (next.isBlank() || next == dnsCsv) return
            engine.updateDNS(next)
            dnsCsv = next
        }
    }

    @Volatile
    private var attached: Attached? = null
    private val listeners = mutableListOf<(Boolean) -> Unit>()

    internal val engine: Engine? get() = attached?.engine
    val host: VpnHost? get() = attached?.host

    @Synchronized
    fun attach(host: VpnHost) {
        if (attached != null) return
        LibboxSetup.ensure(app)
        logBridgeReady = true
        Bridge.setPlatformLogLevel(logLevel.core)
        observer.start()
        val platform = CorePlatform(app, host, observer)
        var created: Engine? = null
        try {
            val engine = Bridge.newEngine(platform).also { created = it }
            engine.setOwnerResolver(platform)
            val current = Attached(host, platform, engine)
            platform.startDefaultInterfaceMonitor { network ->
                runCatching { current.refreshDNS(network) }
            }
            attached = current
            logPump.attach(engine::drainLogs)
            notify(true)
        } catch (e: Exception) {
            platform.closeDefaultInterfaceMonitor()
            runCatching { created?.close() }
            observer.stop()
            throw CoreException.from(e)
        }
    }

    @Synchronized
    fun detach() {
        val current = attached ?: return
        attached = null
        current.platform.closeDefaultInterfaceMonitor()
        runCatching { current.engine.close() }
        logPump.detach()
        notify(false)
        current.platform.closeTun()
        observer.stop()
        LibboxSetup.dropConfigSnapshot(app)
    }

    internal fun requireEngine(): Engine = engine ?: throw CoreException("core: service is not running")

    @Synchronized
    internal fun startOrReload(configJson: String, overrides: PackageOverrides) {
        val current = attached ?: throw CoreException("core: service is not running")
        try {
            current.refreshDNS(observer.current.value)
            current.tunnel.reload(configJson, overrides)
        } catch (e: Exception) {
            throw CoreException.from(e)
        }
    }

    @Synchronized
    internal fun resetNetwork() {
        val current = attached ?: throw CoreException("core: service is not running")
        // StateFlow readers can receive a network change before its native listener runs.
        current.refreshDNS(observer.current.value)
        current.engine.resetNetwork()
    }

    @Synchronized
    fun closeService() {
        val current = attached ?: return
        try {
            current.tunnel.stop()
        } catch (e: Exception) {
            throw CoreException.from(e)
        }
    }

    @Synchronized
    internal fun onAttachChanged(listener: (Boolean) -> Unit) {
        synchronized(listeners) { listeners += listener }
        listener(attached != null)
    }

    private fun notify(value: Boolean) {
        val copy = synchronized(listeners) { listeners.toList() }
        for (listener in copy) listener(value)
    }
}

package moe.desupon.platform.libbox

import android.content.Context
import moe.desupon.core.bridge.Bridge
import moe.desupon.platform.log.CoreException
import java.io.File

/** Process setup for Mihomo; runtime configuration and node credentials stay in memory. */
object LibboxSetup {
    private const val CONFIG_SNAPSHOT = "configuration.json"

    @Volatile
    private var done = false

    fun boxDir(context: Context): File = File(context.noBackupFilesDir, "box")

    fun ensure(context: Context, powerReports: Boolean = false) {
        if (done) return
        synchronized(this) {
            if (done) return
            val box = boxDir(context).apply { mkdirs() }
            scrubConfigSnapshots(box)
            try {
                Bridge.setup(box.path, context.cacheDir.path)
                if (powerReports) Bridge.enableProfiling(box.path)
            } catch (e: Exception) {
                throw CoreException.from(e)
            }
            done = true
        }
    }

    /** Remove old sing-box snapshots on upgrade as well as during shutdown. */
    fun dropConfigSnapshot(context: Context) = scrubConfigSnapshots(boxDir(context))

    internal fun scrubConfigSnapshots(box: File) {
        box.walkTopDown().filter { it.isFile && it.name == CONFIG_SNAPSHOT }.forEach { it.delete() }
    }
}

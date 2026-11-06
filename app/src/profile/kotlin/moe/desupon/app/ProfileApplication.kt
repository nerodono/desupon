package moe.desupon.app

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import moe.desupon.platform.libbox.LibboxSetup
import java.io.ByteArrayInputStream
import java.io.File
import java.util.zip.GZIPInputStream
import kotlin.concurrent.thread

/** Enables native file-based profiling before Koin can initialize the core. */
class ProfileApplication : DesuponApp() {
    override fun onCreate() {
        LibboxSetup.ensure(this, powerReports = true)
        super.onCreate()
    }
}

/** Available only in the profile build, and protected by the shell's DUMP permission. */
class ProfileExportReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_EXPORT) return
        val pending = goAsync()
        val app = context.applicationContext
        thread(name = "profile-export") {
            try {
                val count = exportProfiles(app)
                pending.setResult(Activity.RESULT_OK, "Exported $count CPU profiles", null)
            } catch (e: Exception) {
                pending.setResult(Activity.RESULT_CANCELED, "Export failed: ${e.javaClass.simpleName}", null)
            } finally {
                pending.finish()
            }
        }
    }

    private fun exportProfiles(context: Context): Int {
        val box = LibboxSetup.boxDir(context)
        val destination = checkNotNull(context.getExternalFilesDir("diagnostics"))
        val cutoff = System.currentTimeMillis() - COMPLETION_MARGIN_MS
        var count = 0
        for (directory in listOf(File(box, "power_draft"), File(box, "power_reports"))) {
            for (source in directory.walkTopDown()) {
                if (!source.isFile || !CPU_PROFILE.matches(source.name) || source.lastModified() > cutoff) continue
                // A profile is gzip-compressed; its trailer is written only when native profiling stops.
                val bytes = runCatching {
                    source.readBytes().also { data ->
                        GZIPInputStream(ByteArrayInputStream(data)).use { input ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (input.read(buffer) != -1) {
                                // Reading through EOF verifies the gzip trailer.
                            }
                        }
                    }
                }.getOrNull() ?: continue
                val target = File(destination, source.relativeTo(box).path)
                check(target.parentFile!!.isDirectory || target.parentFile!!.mkdirs())
                target.writeBytes(bytes)
                count++
            }
        }
        return count
    }

    companion object {
        const val ACTION_EXPORT = "moe.desupon.app.EXPORT_CPU_PROFILES"
        // Native samples last 10 seconds; leave time for the final profile flush.
        private const val COMPLETION_MARGIN_MS = 12_000L
        private val CPU_PROFILE = Regex("cpu-[0-9]{6}\\.pb")
    }
}

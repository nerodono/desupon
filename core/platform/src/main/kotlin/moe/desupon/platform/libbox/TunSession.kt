package moe.desupon.platform.libbox

/** Orders native validation and Android TUN ownership across a reload. */
internal class TunSession(
    private val validate: (String) -> Unit,
    private val open: (String, PackageOverrides) -> Int,
    private val start: (String, Int) -> Unit,
    private val stopCore: () -> Unit,
    private val closeTun: () -> Unit,
) {
    fun reload(config: String, apps: PackageOverrides) {
        // Invalid input must leave the existing Android interface and native service intact.
        validate(config)
        val fd = open(config, apps)
        try {
            start(config, fd)
        } catch (error: Exception) {
            // Android has already replaced the old interface. Drop any native copy of either
            // descriptor before closing ours; the caller can now safely roll back its config.
            runCatching(stopCore)
            closeTun()
            throw error
        }
    }

    fun stop() {
        try {
            stopCore()
        } finally {
            closeTun()
        }
    }
}

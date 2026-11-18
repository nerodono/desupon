package moe.desupon.platform.net

/** Serializes registration and delivery, including callbacks already queued when a listener is removed. */
internal class NetworkRegistration<T>(
    private val current: () -> T,
    private val add: ((T) -> Unit) -> Unit,
    private val remove: ((T) -> Unit) -> Unit,
) {
    private var listener: ((T) -> Unit)? = null
    private var generation = 0

    /** Establishing a VPN must not overwrite a newer callback's underlying-network choice. */
    @Synchronized
    fun <R> withCurrent(action: (T) -> R): R = action(current())

    @Synchronized
    fun start(deliver: (T) -> Unit) {
        listener?.let(remove)
        val expected = ++generation
        val forward: (T) -> Unit = {
            synchronized(this) {
                // addListener can race a published value; always read the latest snapshot.
                if (generation == expected) deliver(current())
            }
        }
        listener = forward
        try {
            add(forward)
        } catch (error: Exception) {
            generation++
            listener = null
            remove(forward)
            throw error
        }
    }

    @Synchronized
    fun close() {
        generation++
        listener?.let(remove)
        listener = null
    }
}

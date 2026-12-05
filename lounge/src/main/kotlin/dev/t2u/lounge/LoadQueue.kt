package dev.t2u.lounge

import dev.t2u.upnp.rethrowIfCancellation
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Runs the calls that load a track (a slow lookup takes seconds to minutes) one at a time, in the order the sender sent them,
 * beside the message handling. The batch that asked for a load returns at once, so the reader reads on and a pause, a stop, a
 * seek or a volume change that follows is handled while the load runs; a stop reaches the renderer, which ends the load
 * (its `loadSeq`). A stop or a reset calls [dropPending], so a load that had not started never plays after it.
 *
 * Loads that wait are kept in order: three `next` commands are still three skips. [replacePending] is for a command that names
 * the track itself (a new playlist, which is what the YouTube app sends for a press of Next in a list): the newest choice wins
 * and the loads still waiting never run.
 */
internal class LoadQueue(
    private val scope: CoroutineScope,
    private val onFailure: (Exception) -> Unit,
) {
    private val lock = Any()
    private val pending = ArrayDeque<suspend () -> Unit>()
    private var running = false

    fun submit(load: suspend () -> Unit) = enqueue(load, replace = false)

    /** Like [submit], but the loads still waiting are dropped first. */
    fun replacePending(load: suspend () -> Unit) = enqueue(load, replace = true)

    /** True while a load runs or waits. */
    val busy: Boolean get() = synchronized(lock) { running || pending.isNotEmpty() }

    /**
     * Runs [command] now, or after the loads that run or wait when there are any: a pause or a seek needs the track the
     * load is about to start, and it must follow a Next the sender pressed before it.
     */
    fun afterLoads(command: suspend () -> Unit): Boolean {
        if (!busy) return false
        submit(command)
        return true
    }

    /** Drops the loads that have not started; the one that runs is ended by the stop or the reset itself. */
    fun dropPending() = synchronized(lock) { pending.clear() }

    private fun enqueue(load: suspend () -> Unit, replace: Boolean) {
        val start = synchronized(lock) {
            if (replace) pending.clear()
            pending.addLast(load)
            (!running).also { if (it) running = true }
        }
        if (start) scope.launch { drain() }
    }

    private suspend fun drain() {
        try {
            while (true) {
                val next = synchronized(lock) {
                    pending.removeFirstOrNull().also { if (it == null) running = false }
                } ?: return
                try {
                    next()
                } catch (e: Exception) {
                    e.rethrowIfCancellation()
                    onFailure(e)
                }
            }
        } catch (e: Throwable) {
            // cancelled with the app: nothing runs this queue any more
            synchronized(lock) { pending.clear(); running = false }
            throw e
        }
    }
}

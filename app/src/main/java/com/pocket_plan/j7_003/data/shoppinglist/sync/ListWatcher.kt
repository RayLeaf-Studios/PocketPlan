package com.pocket_plan.j7_003.data.shoppinglist.sync

import kotlin.random.Random

/**
 * Listens to the server's events about one list at a time and connects again whenever the connection is
 * lost (SYNC_PROTOCOL.md, section 10).
 *
 * All methods are called on one thread, which is also where [deliver] has to run what it is given. Only
 * the stream itself is read on a thread of its own, because it stays open for as long as a list is watched.
 *
 * @param deliver Runs a block on the thread this watcher belongs to.
 * @param onEvent Gets the id of the watched list and the event. Never called for a list that is no longer
 * watched.
 */
class ListWatcher(
    private val firstRetryMs: Long = FIRST_RETRY_MS,
    private val deliver: (() -> Unit) -> Unit,
    private val onEvent: (String, ListEvent) -> Unit,
) {
    private var watch: Watch? = null

    /** The watched list if its changes are being reported right now, `null` while there is no connection. */
    val liveListId: String?
        get() = watch?.takeIf { it.live }?.listId

    /** Watches this list and no other. Does nothing if it is being watched already. */
    fun watch(listId: String, open: () -> ListEventStream) {
        if (watch?.listId == listId) return
        stop()
        watch = Watch(listId, open).also { it.start() }
    }

    fun stop() {
        watch?.stop()
        watch = null
    }

    private inner class Watch(val listId: String, private val open: () -> ListEventStream) {
        /** Only used on the watcher's thread. */
        var live = false
            private set

        @Volatile
        private var stopped = false

        @Volatile
        private var stream: ListEventStream? = null

        private val thread = Thread(::run, "PocketSync events").apply { isDaemon = true }

        fun start() = thread.start()

        fun stop() {
            stopped = true
            thread.interrupt() // it may be waiting to connect again
            stream?.let { Thread(it::close, "PocketSync close").start() }
        }

        private fun run() {
            var retryMs = firstRetryMs

            while (!stopped) {
                try {
                    val stream = open().also { stream = it }
                    if (stopped) return
                    stream.read { event ->
                        val changed = event is ListEvent.Changed
                        if (changed) retryMs = firstRetryMs
                        deliverIfWatched {
                            live = changed
                            onEvent(listId, event)
                        }
                    }
                } catch (_: Exception) {
                    // tried again below; that the server cannot be reached is reported by the sync
                }

                if (stopped) return
                deliverIfWatched { live = false }

                try {
                    // spread out, so that not every device returns at once after the server was restarted
                    Thread.sleep(retryMs / 2 + Random.nextLong(retryMs / 2 + 1))
                } catch (_: InterruptedException) {
                    return
                }
                retryMs = minOf(retryMs * 2, LAST_RETRY_MS)
            }
        }

        private fun deliverIfWatched(block: () -> Unit) = deliver { if (watch === this) block() }
    }

    private companion object {
        const val FIRST_RETRY_MS = 1_000L
        const val LAST_RETRY_MS = 30_000L
    }
}

package com.pocket_plan.j7_003.data.shoppinglist.sync

import com.google.gson.Gson
import java.io.BufferedReader
import java.io.IOException
import java.net.HttpURLConnection

/** Tells that a list should be synced (SYNC_PROTOCOL.md, section 10). It never carries the change itself. */
sealed class ListEvent {

    /**
     * The list changed on the server.
     *
     * @property cursor The cursor the list is at now, `null` if the server did not send one.
     */
    data class Changed(val cursor: Long?) : ListEvent()

    /** The list was deleted for every device, or the server never had it. */
    object Deleted : ListEvent()
}

/**
 * The server's events about one list. The connection is made by [read].
 *
 * @param connect Prepares the request without sending it.
 */
class ListEventStream(private val connect: () -> HttpURLConnection) {

    @Volatile
    private var connection: HttpURLConnection? = null

    @Volatile
    private var closed = false

    /**
     * Connects and hands over every event until the stream ends or is closed. Blocks for all that time.
     *
     * @throws IOException if there is no connection, it breaks, or the server refuses the request.
     */
    fun read(onEvent: (ListEvent) -> Unit) {
        val connection = connect().also { connection = it }

        try {
            if (closed) return
            val status = connection.responseCode
            if (status !in 200..299) {
                val error = connection.readError()?.error
                if (status != 404 || error != "LIST_NOT_FOUND") throw IOException("Status $status $error")
                return onEvent(ListEvent.Deleted)
            }

            for (event in connection.inputStream.bufferedReader().listEvents()) {
                if (closed) return
                onEvent(event)
            }
        } finally {
            connection.disconnect()
        }
    }

    /** Ends [read]. Called from another thread, and not from the main thread as it touches the network. */
    fun close() {
        closed = true
        connection?.disconnect()
    }
}

private val gson = Gson()

private class ListChangedDto(val cursor: Long?)

/** Reads server-sent events up to the end of the stream. Heartbeats and unknown events are skipped. */
internal fun BufferedReader.listEvents(): Sequence<ListEvent> = sequence {
    var name = ""
    var data: String? = null

    for (line in lineSequence()) {
        if (line.isEmpty()) {
            data?.let { listEvent(name, it) }?.let { yield(it) }
            name = ""
            data = null
            continue
        }

        // a heartbeat is a comment, a line starting with ':', so its field name is empty
        val value = line.substringAfter(':', "").removePrefix(" ")
        when (line.substringBefore(':')) {
            "event" -> name = value
            "data" -> data = data?.let { "$it\n$value" } ?: value
        }
    }
}

private fun listEvent(name: String, data: String): ListEvent? = when (name) {
    "changed" -> ListEvent.Changed(
        runCatching { gson.fromJson(data, ListChangedDto::class.java).cursor }.getOrNull()
    )
    "deleted" -> ListEvent.Deleted
    else -> null
}

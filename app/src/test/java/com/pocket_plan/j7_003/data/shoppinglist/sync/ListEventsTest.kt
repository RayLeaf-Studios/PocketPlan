package com.pocket_plan.j7_003.data.shoppinglist.sync

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import kotlin.concurrent.thread

/**
 * Checks how the server's events are read and listened to (SYNC_PROTOCOL.md, section 10).
 */
class ListEventsTest {

    private val listId = "6f1c2a52-9d0e-4c3b-8a57-0b6f5d1e2c11"
    private val hlc = Hlc(1794855491745, 0, "a1b2c3")

    /** Stands in for the main thread. */
    private val owner = Executors.newSingleThreadExecutor()
    private val events = LinkedBlockingQueue<Pair<String, ListEvent>>()
    private val watcher = ListWatcher(
        firstRetryMs = 10,
        deliver = { owner.execute(it) },
        onEvent = { id, event -> events.add(id to event) },
    )
    private var server: FakeServer? = null

    @After
    fun tearDown() {
        onOwner { watcher.stop() }
        server?.close()
        owner.shutdownNow()
    }

    private fun <T> onOwner(block: () -> T): T = owner.submit(block).get(5, SECONDS)

    private fun nextEvent() = events.poll(5, SECONDS)

    private fun read(stream: String) = stream.reader().buffered().listEvents().toList()

    private fun changed(cursor: Int) = "event: changed\r\ndata: {\"cursor\":$cursor}\r\n\r\n"

    /** Answers every request with [answer], which gets the number of the request, starting at 1. */
    private fun serve(token: String? = null, answer: OutputStream.(Int) -> Unit): PocketSyncApi {
        val server = FakeServer(answer).also { server = it }
        return PocketSyncApi("http://127.0.0.1:${server.port}", token)
    }

    private fun OutputStream.send(text: String) {
        write(text.toByteArray())
        flush()
    }

    private fun OutputStream.startStream() =
        send("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n")

    private fun OutputStream.refuse(status: String, body: String) =
        send("HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body")

    @Test
    fun `reads the example stream of the protocol`() {
        val stream = ": heartbeat\n\nevent: changed\ndata: {\"cursor\":7}\n\nevent: deleted\ndata: {}\n\n"
        val expected = listOf(ListEvent.Changed(7), ListEvent.Deleted)

        assertEquals(expected, read(stream))
        assertEquals(expected, read(stream.replace("\n", "\r\n")))
    }

    @Test
    fun `skips what it does not know and what is incomplete`() {
        assertEquals(emptyList<ListEvent>(), read("event: renamed\ndata: {}\n\n"))
        assertEquals("an event without data is none", emptyList<ListEvent>(), read("event: deleted\n\n"))
        assertEquals("the stream broke off", listOf(ListEvent.Changed(1)), read(changed(1) + "event: changed\ndata: {\"cur"))
        assertEquals("the hint still counts", listOf(ListEvent.Changed(null)), read("event: changed\ndata: ?\n\n"))
    }

    @Test
    fun `a sync is needed only if there is something to fetch or to send`() {
        val state = SyncedList(listId, "Groceries", 7, SyncField("Groceries", hlc), null)

        assertTrue(state.isUpToDate(ListEvent.Changed(7)))
        assertFalse(state.isUpToDate(ListEvent.Changed(8)))
        assertFalse("the server was restored from a backup", state.isUpToDate(ListEvent.Changed(6)))
        assertFalse(state.isUpToDate(ListEvent.Changed(null)))

        state.nameDirty = true
        assertFalse("changed offline", state.isUpToDate(ListEvent.Changed(7)))
    }

    @Test
    fun `events arrive while the stream stays open`() {
        val goOn = LinkedBlockingQueue<Unit>()
        val api = serve(token = "s3cret") {
            startStream()
            send(": heartbeat\r\n\r\n" + changed(1))
            goOn.take()
            send(changed(2))
            goOn.take()
        }

        onOwner { watcher.watch(listId) { api.listEvents(listId) } }
        assertNull(onOwner { watcher.liveListId })
        assertEquals(listId to ListEvent.Changed(1), nextEvent())
        assertEquals(listId, onOwner { watcher.liveListId })
        goOn.add(Unit)
        assertEquals(listId to ListEvent.Changed(2), nextEvent())

        val request = server!!.requests.single()
        assertEquals("GET /api/v2/lists/$listId/events HTTP/1.1", request.first())
        assertTrue("Authorization: Bearer s3cret" in request)
        assertTrue("Accept: text/event-stream, application/json" in request)
        goOn.add(Unit)
    }

    @Test
    fun `a lost or refused connection is made again`() {
        val api = serve { request ->
            when (request) {
                1 -> Unit // hangs up without an answer
                2 -> refuse("503 Service Unavailable", "")
                else -> {
                    startStream()
                    send(changed(request))
                }
            }
        }

        onOwner { watcher.watch(listId) { api.listEvents(listId) } }

        // hanging up may make HttpURLConnection repeat the request itself, so the first number can vary
        val first = (nextEvent()!!.second as ListEvent.Changed).cursor!!
        assertTrue(first >= 3)
        assertEquals(listId to ListEvent.Changed(first + 1), nextEvent())
    }

    @Test
    fun `a list the server does not have is reported as deleted`() {
        val api = serve { refuse("404 Not Found", """{"error": "LIST_NOT_FOUND", "message": "", "serverTime": 1}""") }

        onOwner { watcher.watch(listId) { api.listEvents(listId) } }

        assertEquals(listId to ListEvent.Deleted, nextEvent())
        assertNull(onOwner { watcher.liveListId })

        MILLISECONDS.sleep(500)
        assertTrue("the pauses have to grow", server!!.requests.size < 15)
    }

    @Test(expected = IOException::class)
    fun `a server without events does not make a list look deleted`() {
        val api = serve { refuse("404 Not Found", "") }

        api.listEvents(listId).read { throw AssertionError("Unexpected $it") }
    }

    @Test
    fun `nothing is reported and no connection is made after stopping`() {
        val api = serve { request ->
            startStream()
            send(changed(request))
        }
        onOwner { watcher.watch(listId) { api.listEvents(listId) } }
        nextEvent()

        onOwner { watcher.stop() }
        events.clear()
        MILLISECONDS.sleep(100) // lets a connection that was just being made finish
        val connections = server!!.requests.size
        MILLISECONDS.sleep(200)

        assertEquals(connections, server!!.requests.size)
        assertTrue(events.isEmpty())
        assertNull(onOwner { watcher.liveListId })
    }

    @Test
    fun `only the list that was selected last is watched`() {
        val api = serve { request ->
            startStream()
            send(changed(request))
            SECONDS.sleep(5)
        }
        onOwner { watcher.watch("a") { api.listEvents("a") } }
        assertEquals("a", nextEvent()!!.first)

        onOwner {
            watcher.watch("b") { api.listEvents("b") }
            watcher.watch("b") { throw AssertionError("Watched already") }
        }

        assertEquals("b", nextEvent()!!.first)
        assertEquals("b", onOwner { watcher.liveListId })
        assertEquals(2, server!!.requests.size)
    }

    private class FakeServer(private val answer: OutputStream.(Int) -> Unit) {
        private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val clients = CopyOnWriteArrayList<Socket>()
        val port: Int = socket.localPort

        /** The lines of the head of every request. */
        val requests = CopyOnWriteArrayList<List<String>>()

        init {
            thread(isDaemon = true) {
                runCatching {
                    while (true) {
                        val client = socket.accept().also(clients::add)
                        thread(isDaemon = true) { runCatching { client.use(::handle) } }
                    }
                }
            }
        }

        private fun handle(client: Socket) {
            val head = client.getInputStream().bufferedReader().lineSequence().takeWhile { it.isNotEmpty() }.toList()
            val number = synchronized(requests) {
                requests.add(head)
                requests.size
            }
            client.getOutputStream().answer(number)
        }

        fun close() {
            socket.close()
            clients.forEach { it.close() }
        }
    }
}

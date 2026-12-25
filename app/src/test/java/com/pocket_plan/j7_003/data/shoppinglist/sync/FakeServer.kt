package com.pocket_plan.j7_003.data.shoppinglist.sync

import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/**
 * An HTTP server on this machine that answers every request with [answer], which gets the number of the
 * request, starting at 1, and writes the whole response itself.
 */
internal class FakeServer(private val answer: OutputStream.(Int) -> Unit) {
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

package com.pocket_plan.j7_003.data.shoppinglist.sync

import com.pocket_plan.j7_003.data.shoppinglist.sync.PocketSyncApi.Result
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Checks how lists are shared with codes and links (SYNC_PROTOCOL.md, section 11).
 */
class ShareCodeTest {

    private val listId = "6f1c2a52-9d0e-4c3b-8a57-0b6f5d1e2c11"
    private var server: FakeServer? = null

    @After
    fun tearDown() {
        server?.close()
    }

    private fun serve(status: String, body: String, token: String? = null): PocketSyncApi {
        val server = FakeServer {
            write("HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
        }.also { server = it }
        return PocketSyncApi("http://127.0.0.1:${server.port}", token)
    }

    @Test
    fun `a code is understood however its digits are grouped`() {
        listOf("48291357", "4829 1357", " 4829-1357\n", "48 29 13 57", "4829.1357", "4829\u00a01357", "4829\u20131357").forEach {
            assertEquals(it, JoinTarget.ByShareCode("48291357"), JoinTarget.parse(it))
        }
        assertEquals(JoinTarget.ByShareCode("00291357"), JoinTarget.parse(ShareCode("00291357", 0).formatted()))
    }

    @Test
    fun `a link, a message with a link and a bare id are understood`() {
        val link = PocketSyncApi("https://sync.example.com", null).joinLink(listId)
        assertEquals("https://sync.example.com/#/join/$listId", link)

        listOf(link, "Join my list \"12345678\": $link", listId, listId.uppercase()).forEach {
            assertEquals(it, JoinTarget.ByListId(listId), JoinTarget.parse(it))
        }
    }

    @Test
    fun `anything else is not understood`() {
        listOf("", "Groceries", "4829135", "482913570", "4829 135a", listId.dropLast(1)).forEach {
            assertNull(it, JoinTarget.parse(it))
        }
    }

    @Test
    fun `gets the code of a list`() {
        val api = serve("200 OK", """{"code": "04291357", "expiresAt": 1794941891745}""", token = "s3cret")

        val result = api.getShareCode(listId) as Result.Success

        assertEquals(ShareCode("04291357", 1794941891745), result.body)
        assertEquals("0429 1357", result.body.formatted())
        val request = server!!.requests.single()
        assertEquals("POST /api/v2/lists/$listId/share-code HTTP/1.1", request.first())
        assertTrue("Authorization: Bearer s3cret" in request)
    }

    @Test
    fun `finds the list of a code`() {
        val api = serve("200 OK", """{"listId": "$listId"}""")

        assertEquals(listId, (api.findListId("04291357") as Result.Success).body)
        assertEquals("GET /api/v2/share-codes/04291357 HTTP/1.1", server!!.requests.single().first())
    }

    @Test
    fun `tells why a code was refused`() {
        val api = serve("429 Too Many Requests", """{"error": "TOO_MANY_ATTEMPTS", "message": "", "serverTime": 1}""")

        val failure = api.findListId("04291357") as Result.Failure

        assertEquals(429, failure.status)
        assertEquals("TOO_MANY_ATTEMPTS", failure.error?.error)
    }

    @Test
    fun `an answer that is not what the protocol defines is not used`() {
        listOf("", "{}", """{"listId": "../x"}""", """{"code": "1234", "expiresAt": 1}""", """{"code": "12345678"}""").forEach {
            val api = serve("200 OK", it)
            assertTrue(it, api.findListId("04291357") is Result.InvalidResponse)
            assertTrue(it, api.getShareCode(listId) is Result.InvalidResponse)
            server!!.close()
        }
    }
}

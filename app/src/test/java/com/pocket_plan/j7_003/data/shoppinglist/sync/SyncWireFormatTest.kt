package com.pocket_plan.j7_003.data.shoppinglist.sync

import com.google.gson.Gson
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Checks the JSON against the examples of SYNC_PROTOCOL.md, section 4.
 */
class SyncWireFormatTest {

    private val gson = Gson()

    @Test
    fun `parses the example answer of the protocol`() {
        val json = """
            {
              "cursor": 7,
              "serverTime": 1794855514569,
              "name": {"value": "Groceries", "hlc": {"physicalTime": 1794855000000, "logicalCounter": 0, "nodeId": "a1b2c3"}},
              "items": [
                {
                  "id": "0d0d6c1e-7a57-4f6e-9b1a-3c2f5e8a9b01",
                  "name": {"value": "Milk", "hlc": {"physicalTime": 1794855491745, "logicalCounter": 0, "nodeId": "a1b2c3"}},
                  "category": {"value": "Km", "hlc": {"physicalTime": 1794855491745, "logicalCounter": 1, "nodeId": "a1b2c3"}},
                  "suggestedUnit": {"value": null, "hlc": {"physicalTime": 1794855491745, "logicalCounter": 2, "nodeId": "a1b2c3"}},
                  "amount": {"value": "1", "hlc": {"physicalTime": 1794855491745, "logicalCounter": 3, "nodeId": "a1b2c3"}},
                  "unit": {"hlc": {"physicalTime": 1794855491745, "logicalCounter": 4, "nodeId": "a1b2c3"}},
                  "checked": {"value": true, "hlc": {"physicalTime": 1794855502113, "logicalCounter": 0, "nodeId": "d4e5f6"}},
                  "deleted": {"value": false, "hlc": {"physicalTime": 1794855491745, "logicalCounter": 6, "nodeId": "a1b2c3"}}
                }
              ]
            }
        """.trimIndent()

        val response = gson.fromJson(json, SyncResponseDto::class.java).toModel()

        assertEquals(7L, response.cursor)
        assertEquals(1794855514569L, response.serverTime)
        assertEquals("Groceries", response.name.value)
        assertNull(response.categoryOrder)

        val milk = response.items.single()
        assertEquals("Milk", milk.name.value)
        assertEquals("Km", milk.category.value)
        assertNull(milk.suggestedUnit.value)
        assertNull("a left-out value is null", milk.unit.value)
        assertEquals("1", milk.amount.value)
        assertTrue(milk.checked.value)
        assertEquals(Hlc(1794855502113, 0, "d4e5f6"), milk.checked.hlc)
        assertFalse(milk.deleted.value)
    }

    @Test
    fun `a sync request has the fields the server expects`() {
        val hlc = Hlc(1794855491745, 0, "a1b2c3")
        val item = SyncItem(
            id = "0d0d6c1e-7a57-4f6e-9b1a-3c2f5e8a9b01",
            name = SyncField("Milk", hlc),
            category = SyncField("Km", hlc),
            suggestedUnit = SyncField(null, hlc),
            amount = SyncField("1", hlc),
            unit = SyncField("l", hlc),
            checked = SyncField(false, hlc),
            deleted = SyncField(false, hlc),
        )
        val request = SyncRequestDto(since = 7, name = null, categoryOrder = null, items = listOf(item.toDto()))

        val json = JsonParser.parseString(gson.toJson(request)).asJsonObject

        assertEquals(setOf("since", "items"), json.keySet())
        val sent = json.getAsJsonArray("items")[0].asJsonObject
        assertEquals(
            setOf("id", "name", "category", "suggestedUnit", "amount", "unit", "checked", "deleted"),
            sent.keySet()
        )
        assertEquals(setOf("physicalTime", "logicalCounter", "nodeId"), sent.getAsJsonObject("name").getAsJsonObject("hlc").keySet())
        assertEquals("Milk", sent.getAsJsonObject("name").get("value").asString)
        // a null value may be left out, the timestamp may not
        assertFalse(sent.getAsJsonObject("suggestedUnit").has("value"))
        assertTrue(sent.getAsJsonObject("suggestedUnit").has("hlc"))
    }

    @Test
    fun `an empty sync request is an empty object`() {
        assertEquals("{\"items\":[]}", gson.toJson(SyncRequestDto(null, null, null, emptyList())))
    }
}

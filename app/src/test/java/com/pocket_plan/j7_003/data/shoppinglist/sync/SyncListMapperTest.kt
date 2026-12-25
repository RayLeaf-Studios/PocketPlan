package com.pocket_plan.j7_003.data.shoppinglist.sync

import com.pocket_plan.j7_003.data.settings.SettingId
import com.pocket_plan.j7_003.data.settings.SettingsManager
import com.pocket_plan.j7_003.data.shoppinglist.ShoppingItem
import com.pocket_plan.j7_003.data.shoppinglist.ShoppingList
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncListMapperTest {

    private var wallTime = 1_000_000L
    private val clock = HybridClock("device-a", wallClock = { wallTime })
    private val stamp: () -> Hlc = clock::next

    private fun item(name: String, tag: String = "Km", amount: String = "1", checked: Boolean = false) =
        ShoppingItem(name, tag, "x", amount, "x", checked)

    private fun listOf(vararg items: ShoppingItem) = ShoppingList().apply { items.forEach { add(it) } }

    private fun shared(list: ShoppingList) =
        SyncListMapper.createState("6f1c2a52-9d0e-4c3b-8a57-0b6f5d1e2c11", "Groceries", list, stamp)

    private fun ShoppingList.items(): List<ShoppingItem> = flatMap { it.second.drop(1) }

    private fun SyncedList.byName(name: String) = items.values.single { it.name.value == name }

    private fun set(setting: SettingId, value: Boolean) {
        SettingsManager.settings[setting.name] = value
    }

    /** Another device checks or unchecks an item, and this one shows it. */
    private fun checkRemotely(state: SyncedList, list: ShoppingList, name: String, checked: Boolean) {
        val item = state.byName(name)
        state.items[item.id] = item.copy(checked = SyncField(checked, stamp()))
        SyncListMapper.project(state, list)
    }

    @After
    fun resetSettings() = SettingsManager.settings.clear()

    // --- clock ---------------------------------------------------------------------------------

    @Test
    fun `clock is monotonic when the wall clock stands still or goes back`() {
        val first = clock.next()
        val second = clock.next()
        wallTime -= 5_000
        val third = clock.next()

        assertTrue(first < second)
        assertTrue(second < third)
        assertEquals(first.physicalTime, third.physicalTime)
    }

    @Test
    fun `clock continues after a later timestamp seen elsewhere`() {
        clock.observe(Hlc(wallTime + 60_000, 7, "device-b"))
        val next = clock.next()

        assertEquals(wallTime + 60_000, next.physicalTime)
        assertEquals(8, next.logicalCounter)
    }

    @Test
    fun `rewind goes back to the confirmed timestamp, not further`() {
        clock.confirm(Hlc(wallTime + 1_000, 3, "device-b"))
        clock.observe(Hlc(wallTime + 900_000, 0, "device-a"))
        clock.rewind()

        assertEquals(Hlc(wallTime + 1_000, 4, "device-a"), clock.next())
    }

    // --- merge ---------------------------------------------------------------------------------

    @Test
    fun `field merge is commutative, also for tied timestamps`() {
        val hlc = Hlc(5, 0, "same")
        val a = SyncField("Milk", hlc)
        val b = SyncField("Butter", hlc)
        val later = SyncField("Bread", Hlc(6, 0, "other"))

        assertEquals(a.merge(b), b.merge(a))
        assertEquals("Milk", a.merge(b).value)
        assertEquals(later, a.merge(later))
        assertEquals(later, later.merge(a))
    }

    @Test
    fun `item merge keeps the later write of every field`() {
        val list = listOf(item("Butter"))
        val state = shared(list)
        val base = state.byName("Butter")

        val checkedOnA = base.copy(checked = SyncField(true, Hlc(wallTime + 10, 0, "device-a")))
        val amountOnB = base.copy(amount = SyncField("2", Hlc(wallTime + 20, 0, "device-b")))

        val merged = checkedOnA.merge(amountOnB)
        assertEquals(merged, amountOnB.merge(checkedOnA))
        assertTrue(merged.checked.value)
        assertEquals("2", merged.amount.value)
    }

    // --- local changes -------------------------------------------------------------------------

    @Test
    fun `sharing gives every item an id and marks everything as pending`() {
        val list = listOf(item("Milk"), item("Milk"), item("Apples", tag = "Ob"))
        val state = shared(list)

        assertEquals(3, state.items.size)
        assertEquals(3, list.items().mapNotNull { it.id }.toSet().size)
        assertEquals(state.items.keys, state.dirtyItems)
        assertEquals(state.items.keys, state.unsyncedAdds)
        assertTrue(state.nameDirty)
        assertEquals(listOf("Km", "Ob").sorted(), state.categoryOrder!!.value.sorted())
    }

    @Test
    fun `checking an item writes only its checked field`() {
        val list = listOf(item("Butter"), item("Eggs"))
        val state = shared(list)
        state.dirtyItems.clear()
        val before = state.byName("Butter")

        list.items().single { it.name == "Butter" }.checked = true
        assertTrue(SyncListMapper.reconcile(state, list, stamp).changed)

        val after = state.byName("Butter")
        assertTrue(after.checked.value)
        assertTrue(after.checked.hlc > before.checked.hlc)
        assertEquals(before.copy(checked = after.checked), after)
        assertEquals(setOf(after.id), state.dirtyItems)
    }

    @Test
    fun `nothing changed means nothing is written`() {
        val list = listOf(item("Butter"))
        val state = shared(list)

        assertFalse(SyncListMapper.reconcile(state, list, stamp).changed)
    }

    @Test
    fun `removing an item writes a tombstone and undo clears it`() {
        val list = listOf(item("Butter"), item("Eggs"))
        val state = shared(list)
        val butter = list.items().single { it.name == "Butter" }
        val (tag, position) = list.locate(butter)!!

        val removed = list.removeItem(tag, position).first!!
        SyncListMapper.reconcile(state, list, stamp)
        assertTrue(state.items.getValue(butter.id!!).deleted.value)

        list.add(removed)
        SyncListMapper.reconcile(state, list, stamp)
        assertFalse(state.items.getValue(butter.id!!).deleted.value)
        assertEquals(2, state.items.size)
    }

    @Test
    fun `an edit keeps the id and writes only the changed fields`() {
        val list = listOf(item("Butter"))
        val state = shared(list)
        val original = list.items().single()
        val before = state.items.getValue(original.id!!)

        // what the edit dialog does: remove the original, add a new object with the same id
        val (tag, position) = list.locate(original)!!
        list.removeItem(tag, position)
        list.add(item("Butter", amount = "3").also { it.id = original.id })
        SyncListMapper.reconcile(state, list, stamp)

        val after = state.items.getValue(original.id!!)
        assertEquals("3", after.amount.value)
        assertEquals(before.copy(amount = after.amount), after)
    }

    @Test
    fun `an unknown category is kept until the user picks another one`() {
        val list = ShoppingList()
        val state = shared(list)
        val remote = SyncItem(
            id = "0d0d6c1e-7a57-4f6e-9b1a-3c2f5e8a9b01",
            name = SyncField("Oat drink", stamp()),
            category = SyncField("Xy", stamp()),
            suggestedUnit = SyncField(null, stamp()),
            amount = SyncField(null, stamp()),
            unit = SyncField(null, stamp()),
            checked = SyncField(false, stamp()),
            deleted = SyncField(false, stamp()),
        )
        state.items[remote.id] = remote
        SyncListMapper.project(state, list)

        val shown = list.items().single()
        assertEquals("So", shown.tag)
        assertFalse(SyncListMapper.reconcile(state, list, stamp).changed)
        assertEquals("Xy", state.items.getValue(remote.id).category.value)

        shown.tag = "Ob"
        assertTrue(SyncListMapper.reconcile(state, list, stamp).changed)
        assertEquals("Ob", state.items.getValue(remote.id).category.value)
    }

    @Test
    fun `items that occur twice are reported and removed by the next projection`() {
        val list = listOf(item("Butter"))
        val state = shared(list)
        val copy = list.items().single().copy(checked = true)
        list.add(copy)
        assertEquals(2, list.items().size)

        val result = SyncListMapper.reconcile(state, list, stamp)

        // the list itself is left alone while it is being saved, only the first occurrence counts
        assertTrue(result.duplicates)
        assertFalse(result.changed)
        assertEquals(2, list.items().size)
        assertEquals(1, state.items.size)

        SyncListMapper.project(state, list)
        assertEquals(1, list.items().size)
        assertFalse(list.items().single().checked)
    }

    @Test
    fun `a category added after a projection goes to the end`() {
        val list = listOf(item("Butter", tag = "Km"), item("Apples", tag = "Ob"), item("Water", tag = "Gt"))
        val state = shared(list)
        state.categoryOrder = SyncField(listOf("Gt", "Bw", "Tk", "Km", "Ob"), stamp())
        SyncListMapper.project(state, list)

        list.add(item("Bread", tag = "Bw"))

        assertEquals(listOf("Gt", "Km", "Ob", "Bw"), list.map { it.first })
    }

    // --- remote changes ------------------------------------------------------------------------

    @Test
    fun `projecting the state shows it without causing writes`() {
        val list = listOf(item("Butter"), item("Apples", tag = "Ob"))
        val state = shared(list)
        val apples = state.byName("Apples")
        state.items[apples.id] = apples.copy(deleted = SyncField(true, stamp()))
        val butter = state.byName("Butter")
        state.items[butter.id] = butter.copy(name = SyncField("Salted butter", stamp()))
        val butterObject = list.items().single { it.id == butter.id }

        SyncListMapper.project(state, list)

        assertEquals(listOf("Salted butter"), list.items().map { it.name })
        assertEquals(listOf("Km"), list.map { it.first })
        assertTrue("item objects are reused", list.items().single() === butterObject)
        assertFalse(SyncListMapper.reconcile(state, list, stamp).changed)
    }

    @Test
    fun `projection keeps the expansion state of categories`() {
        val list = listOf(item("Butter"))
        val state = shared(list)
        list[0].second[0].checked = false // collapsed

        val eggs = SyncItem(
            id = SyncListMapper.newId(),
            name = SyncField("Eggs", stamp()),
            category = SyncField("Km", stamp()),
            suggestedUnit = SyncField("x", stamp()),
            amount = SyncField("6", stamp()),
            unit = SyncField("x", stamp()),
            checked = SyncField(false, stamp()),
            deleted = SyncField(false, stamp()),
        )
        state.items[eggs.id] = eggs
        SyncListMapper.project(state, list)

        assertFalse(list.isTagExpanded("Km"))
        assertEquals(listOf("Butter", "Eggs"), list.items().map { it.name })
    }

    @Test
    fun `a category completed elsewhere collapses only if this device is set to`() {
        listOf(true, false).forEach { collapse ->
            set(SettingId.COLLAPSE_CHECKED_SUBLISTS, collapse)
            val list = listOf(item("Butter"), item("Eggs"), item("Apples", tag = "Ob"))
            val state = shared(list)

            checkRemotely(state, list, "Butter", true)
            assertTrue("not complete yet", list.isTagExpanded("Km"))

            checkRemotely(state, list, "Eggs", true)
            assertEquals(!collapse, list.isTagExpanded("Km"))
            assertTrue("other categories stay as they are", list.isTagExpanded("Ob"))
        }
    }

    @Test
    fun `a category is complete as well once its last unchecked item is deleted elsewhere`() {
        val list = listOf(item("Butter", checked = true), item("Eggs"))
        val state = shared(list)
        val eggs = state.byName("Eggs")
        state.items[eggs.id] = eggs.copy(deleted = SyncField(true, stamp()))

        SyncListMapper.project(state, list)

        assertFalse(list.isTagExpanded("Km"))
    }

    @Test
    fun `a completed category the user expanded again stays expanded`() {
        val list = listOf(item("Butter"), item("Apples", tag = "Ob"))
        val state = shared(list)
        checkRemotely(state, list, "Butter", true)
        list.flipExpansionState("Km")

        checkRemotely(state, list, "Apples", true)

        assertTrue(list.isTagExpanded("Km"))
        assertFalse(list.isTagExpanded("Ob"))
    }

    @Test
    fun `a completed category that is reopened elsewhere expands`() {
        val list = listOf(item("Butter"), item("Apples", tag = "Ob"))
        val state = shared(list)
        checkRemotely(state, list, "Butter", true)

        checkRemotely(state, list, "Butter", false)

        assertTrue(list.isTagExpanded("Km"))
    }

    @Test
    fun `changes from elsewhere never expand a second category if only one may be`() {
        set(SettingId.EXPAND_ONE_CATEGORY, true)
        val list = listOf(item("Butter", checked = true), item("Apples", tag = "Ob"), item("Bread", tag = "Bw"))
        val state = shared(list)
        list.collapseAllTags()
        list.flipExpansionState("Ob")

        checkRemotely(state, list, "Butter", false)
        assertEquals(listOf("Ob"), list.map { it.first }.filter(list::isTagExpanded))

        // once the expanded one is completed and collapses, there is room for another one
        checkRemotely(state, list, "Butter", true)
        checkRemotely(state, list, "Apples", true)
        checkRemotely(state, list, "Butter", false)
        assertEquals(listOf("Km"), list.map { it.first }.filter(list::isTagExpanded))
    }

    @Test
    fun `completed categories of a joined list start collapsed`() {
        val state = shared(listOf(item("Butter", checked = true), item("Apples", tag = "Ob")))
        val joined = ShoppingList()

        SyncListMapper.project(state, joined)

        assertFalse(joined.isTagExpanded("Km"))
        assertTrue(joined.isTagExpanded("Ob"))
    }

    @Test
    fun `the expansion state is not synced`() {
        val list = listOf(item("Butter"), item("Apples", tag = "Ob"))
        val state = shared(list)

        list.collapseAllTags()
        assertFalse(SyncListMapper.reconcile(state, list, stamp).changed)
        list.expandAllTags()
        assertFalse(SyncListMapper.reconcile(state, list, stamp).changed)
    }

    @Test
    fun `projection follows the synced category order`() {
        val list = listOf(item("Butter", tag = "Km"), item("Apples", tag = "Ob"), item("Water", tag = "Gt"))
        val state = shared(list)
        state.categoryOrder = SyncField(listOf("Gt", "Km", "Ob"), stamp())

        SyncListMapper.project(state, list)

        assertEquals(listOf("Gt", "Km", "Ob"), list.map { it.first })
    }

    @Test
    fun `reordering keeps codes this device does not show behind its own`() {
        val list = listOf(item("Butter", tag = "Km"), item("Apples", tag = "Ob"))
        val state = shared(list)
        state.categoryOrder = SyncField(listOf("Ob", "Bw", "Km"), stamp())
        state.categoryOrderDirty = false

        // the user drags Km above Ob
        val km = list.first { it.first == "Km" }
        list.remove(km)
        list.add(0, km)
        assertTrue(SyncListMapper.reconcileCategoryOrder(state, list, stamp))

        assertEquals(listOf("Km", "Ob", "Bw"), state.categoryOrder!!.value)
        assertTrue(state.categoryOrderDirty)
        assertFalse(SyncListMapper.reconcileCategoryOrder(state, list, stamp))
    }

    @Test
    fun `restamping replaces only this device's timestamps that are ahead`() {
        val list = listOf(item("Butter"))
        val state = shared(list)
        val butter = state.byName("Butter")
        val fromB = SyncField<String?>("2", Hlc(wallTime + 900_000, 0, "device-b"))
        val ahead = butter.copy(amount = fromB, checked = SyncField(true, Hlc(wallTime + 900_000, 0, "device-a")))

        val fixed = ahead.restampAhead("device-a", wallTime, stamp)

        assertEquals(fromB, fixed.amount)
        assertTrue(fixed.checked.value)
        assertNotEquals(ahead.checked.hlc, fixed.checked.hlc)
        assertEquals(butter.name, fixed.name)
    }

    // --- wire format ---------------------------------------------------------------------------

    @Test
    fun `items survive the wire format`() {
        val list = listOf(item("Butter", amount = ""))
        val state = shared(list)
        val butter = state.byName("Butter").copy(unit = SyncField(null, stamp()))

        assertEquals(butter, butter.toDto().toModel())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an item without timestamp is refused`() {
        ShoppingItemDto(
            id = "x", name = StringFieldDto("Milk", null), category = StringFieldDto("Km", null),
            suggestedUnit = null, amount = null, unit = null, checked = null, deleted = null,
        ).toModel()
    }

    @Test
    fun `server addresses are normalized`() {
        assertEquals("http://10.0.2.2:8080", PocketSyncApi.normalizeBaseUrl(" http://10.0.2.2:8080/ "))
        assertEquals("https://sync.example.com", PocketSyncApi.normalizeBaseUrl("sync.example.com"))
        assertNull(PocketSyncApi.normalizeBaseUrl(""))
        assertNull(PocketSyncApi.normalizeBaseUrl("ftp://example.com"))
        assertNotNull(PocketSyncApi.normalizeBaseUrl("https://example.com/pocketsync"))
    }
}

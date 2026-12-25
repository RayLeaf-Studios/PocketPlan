package com.pocket_plan.j7_003.data.shoppinglist

import com.pocket_plan.j7_003.data.settings.SettingId
import com.pocket_plan.j7_003.data.settings.SettingsManager
import com.pocket_plan.j7_003.data.shoppinglist.sync.Hlc
import com.pocket_plan.j7_003.data.shoppinglist.sync.HybridClock
import com.pocket_plan.j7_003.data.shoppinglist.sync.SyncField
import com.pocket_plan.j7_003.data.shoppinglist.sync.SyncListMapper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Checks that completed categories move down only if the setting says so.
 */
class ShoppingListTest {

    private val stamp: () -> Hlc = HybridClock("device-a")::next

    private fun item(name: String, tag: String) = ShoppingItem(name, tag, "x", "1", "x", false)

    /** Km, Ob and Gt, in this order. */
    private fun threeCategories() = ShoppingList().apply {
        add(item("Butter", "Km"))
        add(item("Apples", "Ob"))
        add(item("Water", "Gt"))
    }

    private fun ShoppingList.tags() = map { it.first }

    private fun moveCheckedDown(value: Boolean) {
        SettingsManager.settings[SettingId.MOVE_CHECKED_DOWN.name] = value
    }

    @After
    fun resetSettings() = SettingsManager.settings.clear()

    @Test
    fun `adding an item moves completed categories down only if set to`() {
        mapOf(true to listOf("Ob", "Gt", "Km"), false to listOf("Km", "Ob", "Gt")).forEach { (setting, expected) ->
            moveCheckedDown(setting)
            val list = threeCategories()
            list.flipItemCheckedState("Km", 0)

            list.add(item("Pears", "Ob"))

            assertEquals(expected, list.tags())
        }
    }

    @Test
    fun `a new category goes above the completed ones, or to the end if those stay`() {
        mapOf(true to listOf("Km", "Ob", "Bw", "Gt"), false to listOf("Km", "Ob", "Gt", "Bw")).forEach { (setting, expected) ->
            moveCheckedDown(setting)
            val list = threeCategories()
            list.flipItemCheckedState("Gt", 0)

            list.add(item("Bread", "Bw"))

            assertEquals(expected, list.tags())
        }
    }

    @Test
    fun `a category completed on another device moves down only if set to`() {
        mapOf(true to listOf("Ob", "Gt", "Km"), false to listOf("Km", "Ob", "Gt")).forEach { (setting, expected) ->
            moveCheckedDown(setting)
            val list = threeCategories()
            val state = SyncListMapper.createState("id", "Groceries", list, stamp)
            val butter = state.items.values.single { it.name.value == "Butter" }
            state.items[butter.id] = butter.copy(checked = SyncField(true, stamp()))

            SyncListMapper.project(state, list)

            assertEquals(expected, list.tags())
        }
    }

    @Test
    fun `a completed category stays where it was dragged to`() {
        moveCheckedDown(false)
        val list = threeCategories()
        list.flipItemCheckedState("Km", 0)

        // what the shopping screen does after Km was dragged between Ob and Gt
        list.add(1, list.removeAt(0))
        list.updateOrder()

        assertNull(list.sortCategoriesByChecked("Km"))
        assertEquals(listOf("Ob", "Km", "Gt"), list.tags())
    }
}

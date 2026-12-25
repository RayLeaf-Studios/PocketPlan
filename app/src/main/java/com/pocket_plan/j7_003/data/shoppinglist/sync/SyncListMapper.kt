package com.pocket_plan.j7_003.data.shoppinglist.sync

import com.pocket_plan.j7_003.data.settings.SettingId
import com.pocket_plan.j7_003.data.settings.SettingsManager
import com.pocket_plan.j7_003.data.shoppinglist.ShoppingCategories
import com.pocket_plan.j7_003.data.shoppinglist.ShoppingItem
import com.pocket_plan.j7_003.data.shoppinglist.ShoppingList
import java.util.UUID

/**
 * Translates between PocketPlan's shopping list (categories with marker items, items without identity
 * of their own) and the flat, id-keyed state that is synced (SYNC_PROTOCOL.md, section 2).
 *
 * Local changes are not recorded action by action. Instead [reconcile] compares the local list with the
 * synced state after every save and stamps exactly the fields whose value differs. That covers every
 * action the app offers, including the bulk actions, and the edits on other devices that [project]
 * applies never show up as local changes, because the projected list matches the state.
 */
object SyncListMapper {
    const val MAX_LIST_NAME_LENGTH = 50
    const val MAX_ITEM_NAME_LENGTH = 200
    const val MAX_SHORT_TEXT_LENGTH = 32
    const val MAX_CATEGORIES = 200

    /** The list name as it is synced. Local names are never blank. */
    fun syncListName(localName: String): String = localName.trim().take(MAX_LIST_NAME_LENGTH)

    fun newId(): String = UUID.randomUUID().toString()

    /**
     * Creates the synced state for a local list that is about to be shared. Every item gets a new id and
     * every field a timestamp.
     */
    fun createState(listId: String, localName: String, list: ShoppingList, stamp: () -> Hlc): SyncedList {
        list.forEach { category -> category.second.drop(1).forEach { it.id = null } }

        val order = localCategoryOrder(list)
        val state = SyncedList(
            listId = listId,
            localName = localName,
            cursor = null,
            name = SyncField(syncListName(localName), stamp()),
            categoryOrder = if (order.isEmpty()) null else SyncField(order, stamp()),
            nameDirty = true,
            categoryOrderDirty = order.isNotEmpty(),
        )
        reconcile(state, list, stamp)
        return state
    }

    /**
     * @property changed The synced state changed.
     * @property duplicates An item occurs twice in the local list (possible after an undo raced a
     * sync). Only its first occurrence was taken into account; [project] removes the other one.
     */
    class Reconciled(val changed: Boolean, val duplicates: Boolean)

    /**
     * Brings [state] up to date with the local [list]: items without id are new, items that are missing
     * locally were deleted, and fields whose value differs were edited.
     *
     * This runs while the list is saved, which can happen in the middle of an operation that iterates
     * over the list, so it never adds or removes elements of [list]; it only sets missing item ids.
     */
    fun reconcile(state: SyncedList, list: ShoppingList, stamp: () -> Hlc): Reconciled {
        var changed = false
        var duplicates = false
        val seen = HashSet<String>()

        list.forEach { category ->
            category.second.drop(1).forEach { item ->
                val id = item.id ?: newId().also { item.id = it }

                if (!seen.add(id)) {
                    duplicates = true
                    return@forEach
                }

                val synced = state.items[id]
                val updated = if (synced == null) newItem(id, item, stamp) else applyLocal(synced, item, stamp)

                if (updated != synced) {
                    if (synced == null) state.unsyncedAdds.add(id)
                    state.items[id] = updated
                    state.dirtyItems.add(id)
                    changed = true
                }
            }
        }

        state.items.values.toList().forEach { synced ->
            if (!synced.deleted.value && synced.id !in seen) {
                state.items[synced.id] = synced.copy(deleted = SyncField(true, stamp()))
                state.dirtyItems.add(synced.id)
                changed = true
            }
        }

        return Reconciled(changed, duplicates)
    }

    /**
     * Writes a new category order if the local order of categories differs from the synced one.
     * Codes this device does not show (for example from categories it has no items of) keep their
     * relative order behind the local ones.
     *
     * @return `true` if [state] changed.
     */
    fun reconcileCategoryOrder(state: SyncedList, list: ShoppingList, stamp: () -> Hlc): Boolean {
        val local = localCategoryOrder(list)
        val previous = state.categoryOrder?.value ?: emptyList()
        val order = (local + previous.filter { it !in local }).distinct().take(MAX_CATEGORIES)

        if (order == previous) return false

        state.categoryOrder = SyncField(order, stamp())
        state.categoryOrderDirty = true
        return true
    }

    /**
     * Shows [state] in the local [list]. Item objects are reused by id, so references held by the UI
     * (undo queue, open edit dialog) stay valid.
     *
     * Which categories are expanded is not synced. Every category keeps its expansion state, except that
     * completing or reopening it on another device has the effect the settings of this device give it.
     */
    fun project(state: SyncedList, list: ShoppingList) {
        val existingItems = HashMap<String, ShoppingItem>()
        val markers = LinkedHashMap<String, ShoppingItem>()
        val completedBefore = HashSet<String>()
        list.forEach { category ->
            category.second.firstOrNull()?.let { markers.getOrPut(category.first) { it } }
            if (list.areAllChecked(category.first)) completedBefore.add(category.first)
            category.second.drop(1).forEach { item -> item.id?.let { existingItems.getOrPut(it) { item } } }
        }

        val visible = state.items.values
            .filter { !it.deleted.value }
            .groupBy { ShoppingCategories.normalizeTag(it.category.value) }

        val categories = LinkedHashMap<String, ArrayList<ShoppingItem>>()
        markers.forEach { (tag, marker) -> if (tag in visible) categories[tag] = arrayListOf(marker) }

        val completed = visible.filterValues { items -> items.all { it.checked.value } }.keys
        val collapseCompleted = SettingsManager.getSetting(SettingId.COLLAPSE_CHECKED_SUBLISTS) as Boolean
        val expandOne = SettingsManager.getSetting(SettingId.EXPAND_ONE_CATEGORY) as Boolean

        if (collapseCompleted) {
            categories.forEach { (tag, items) ->
                if (tag in completed && tag !in completedBefore) items[0].checked = false
            }
        }

        var somethingExpanded = categories.values.any { it[0].checked }

        if (collapseCompleted) {
            categories.forEach { (tag, items) ->
                val reopened = tag in completedBefore && tag !in completed
                if (reopened && !(expandOne && somethingExpanded)) {
                    items[0].checked = true
                    somethingExpanded = true
                }
            }
        }

        var nextPosition = (markers.values.mapNotNull { it.amount?.toIntOrNull() }.maxOrNull() ?: -1) + 1

        visible.keys.sortedBy { ShoppingCategories.sortKey(it) }.forEach { tag ->
            if (tag !in categories) {
                val expanded = !(expandOne && somethingExpanded) && !(collapseCompleted && tag in completed)
                somethingExpanded = somethingExpanded || expanded
                categories[tag] = arrayListOf(ShoppingItem(tag, expanded, (nextPosition++).toString()))
            }
        }

        visible.forEach { (tag, items) ->
            val target = categories.getValue(tag)
            items.forEach { synced ->
                val item = existingItems[synced.id]
                    ?: ShoppingItem(null, tag, null, null, null, false, synced.id)
                item.name = synced.name.value
                item.tag = tag
                item.suggestedUnit = synced.suggestedUnit.value
                item.amount = synced.amount.value
                item.unit = synced.unit.value
                item.checked = synced.checked.value
                target.add(item)
            }
        }

        list.replaceContent(categories.map { Pair(it.key, it.value) }, state.categoryOrder?.value)
    }

    fun localCategoryOrder(list: ShoppingList): List<String> =
        list.map { it.first }.distinct().take(MAX_CATEGORIES)

    private fun newItem(id: String, item: ShoppingItem, stamp: () -> Hlc) = SyncItem(
        id = id,
        name = SyncField(syncName(item), stamp()),
        category = SyncField(item.tag, stamp()),
        suggestedUnit = SyncField(syncShort(item.suggestedUnit), stamp()),
        amount = SyncField(syncShort(item.amount), stamp()),
        unit = SyncField(syncShort(item.unit), stamp()),
        checked = SyncField(item.checked, stamp()),
        deleted = SyncField(false, stamp()),
    )

    /**
     * Stamps the fields of [synced] whose value differs from the local [item], and only those.
     */
    private fun applyLocal(synced: SyncItem, item: ShoppingItem, stamp: () -> Hlc): SyncItem {
        var result = synced

        val name = syncName(item)
        if (result.name.value != name) result = result.copy(name = SyncField(name, stamp()))

        // A code this app does not know is shown as the default category. It stays as it is in the
        // synced state until the user actually picks another category.
        if (ShoppingCategories.normalizeTag(result.category.value) != item.tag) {
            result = result.copy(category = SyncField(item.tag, stamp()))
        }

        val suggestedUnit = syncShort(item.suggestedUnit)
        if (result.suggestedUnit.value != suggestedUnit) {
            result = result.copy(suggestedUnit = SyncField(suggestedUnit, stamp()))
        }

        val amount = syncShort(item.amount)
        if (result.amount.value != amount) result = result.copy(amount = SyncField(amount, stamp()))

        val unit = syncShort(item.unit)
        if (result.unit.value != unit) result = result.copy(unit = SyncField(unit, stamp()))

        if (result.checked.value != item.checked) result = result.copy(checked = SyncField(item.checked, stamp()))

        if (result.deleted.value) result = result.copy(deleted = SyncField(false, stamp()))

        return result
    }

    private fun syncName(item: ShoppingItem): String = (item.name ?: "").take(MAX_ITEM_NAME_LENGTH)

    private fun syncShort(value: String?): String? = value?.take(MAX_SHORT_TEXT_LENGTH)
}

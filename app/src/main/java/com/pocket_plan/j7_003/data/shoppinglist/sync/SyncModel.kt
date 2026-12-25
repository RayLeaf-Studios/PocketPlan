package com.pocket_plan.j7_003.data.shoppinglist.sync

/**
 * A hybrid logical clock timestamp as used by PocketSync (see SYNC_PROTOCOL.md, section 2).
 *
 * Timestamps are ordered by [physicalTime], then [logicalCounter], then [nodeId], exactly the way the
 * server orders them, so every replica picks the same winner for any two writes.
 */
data class Hlc(
    val physicalTime: Long,
    val logicalCounter: Int,
    val nodeId: String,
) : Comparable<Hlc> {

    override fun compareTo(other: Hlc): Int = ORDER.compare(this, other)

    private companion object {
        val ORDER: Comparator<Hlc> = compareBy({ it.physicalTime }, { it.logicalCounter }, { it.nodeId })
    }
}

/**
 * A last-writer-wins value: the value together with the timestamp of the write that set it.
 */
data class SyncField<T>(val value: T, val hlc: Hlc) {

    /**
     * Returns whichever of the two fields was written later. A tie between identical timestamps (only
     * possible if two installations share a node id) is broken by the value, the same way the server
     * does it, so the result never depends on the order of the arguments.
     */
    fun merge(other: SyncField<T>): SyncField<T> {
        val byClock = hlc.compareTo(other.hlc)

        return when {
            byClock > 0 -> this
            byClock < 0 -> other
            compareTied(value, other.value) >= 0 -> this
            else -> other
        }
    }
}

/**
 * The synced state of one shopping item. Every property except [id] is a last-writer-wins field.
 */
data class SyncItem(
    val id: String,
    val name: SyncField<String>,
    val category: SyncField<String>,
    val suggestedUnit: SyncField<String?>,
    val amount: SyncField<String?>,
    val unit: SyncField<String?>,
    val checked: SyncField<Boolean>,
    val deleted: SyncField<Boolean>,
) {

    /**
     * Merges two versions of the same item field by field.
     */
    fun merge(other: SyncItem): SyncItem {
        require(id == other.id) { "Cannot merge item '$id' with item '${other.id}'" }

        return SyncItem(
            id = id,
            name = name.merge(other.name),
            category = category.merge(other.category),
            suggestedUnit = suggestedUnit.merge(other.suggestedUnit),
            amount = amount.merge(other.amount),
            unit = unit.merge(other.unit),
            checked = checked.merge(other.checked),
            deleted = deleted.merge(other.deleted),
        )
    }

    fun timestamps(): List<Hlc> = listOf(
        name.hlc, category.hlc, suggestedUnit.hlc, amount.hlc, unit.hlc, checked.hlc, deleted.hlc
    )

    /**
     * Gives every field that this installation wrote with a timestamp later than [now] a new timestamp
     * from [stamp], keeping its value. Used after the server refused timestamps as too far ahead.
     */
    fun restampAhead(nodeId: String, now: Long, stamp: () -> Hlc): SyncItem {
        fun <T> SyncField<T>.fix(): SyncField<T> =
            if (hlc.nodeId == nodeId && hlc.physicalTime > now) copy(hlc = stamp()) else this

        return SyncItem(
            id = id,
            name = name.fix(),
            category = category.fix(),
            suggestedUnit = suggestedUnit.fix(),
            amount = amount.fix(),
            unit = unit.fix(),
            checked = checked.fix(),
            deleted = deleted.fix(),
        )
    }
}

/**
 * Everything this device keeps about one synced shopping list.
 *
 * @property listId The UUID of the list on the server. Whoever knows it can read and change the list.
 * @property localName The name of the local list (tab) this state is bound to. It can differ from [name]
 * if another local list already had that name.
 * @property cursor The cursor of the last successful sync, `null` before the first one.
 * @property items The synced items by id, deleted ones included.
 * @property dirtyItems Ids of the items changed on this device since they were last sent to the server.
 * @property unsyncedAdds Ids of the items added on this device that the server has not acknowledged yet.
 * They survive a resync (SYNC_PROTOCOL.md, section 7).
 */
class SyncedList(
    val listId: String,
    var localName: String,
    var cursor: Long?,
    var name: SyncField<String>,
    var categoryOrder: SyncField<List<String>>?,
    val items: LinkedHashMap<String, SyncItem> = LinkedHashMap(),
    val dirtyItems: LinkedHashSet<String> = LinkedHashSet(),
    var nameDirty: Boolean = false,
    var categoryOrderDirty: Boolean = false,
    val unsyncedAdds: LinkedHashSet<String> = LinkedHashSet(),
) {

    /** Whether something was changed on this device that the server has not acknowledged yet. */
    fun hasChanges() = dirtyItems.isNotEmpty() || nameDirty || categoryOrderDirty

    /** Whether a sync after [event] would neither fetch nor send anything. */
    fun isUpToDate(event: ListEvent.Changed) = event.cursor != null && event.cursor == cursor && !hasChanges()

    fun allTimestamps(): Sequence<Hlc> =
        sequenceOf(name.hlc) + listOfNotNull(categoryOrder?.hlc).asSequence() +
            items.values.asSequence().flatMap { it.timestamps() }
}

/**
 * A total order on field values, used only to break a tie between identical timestamps.
 * `null` sorts first, strings compare by UTF-16 code unit and lists compare element by element.
 */
private fun compareTied(first: Any?, second: Any?): Int = when {
    first == second -> 0
    first == null -> -1
    second == null -> 1
    first is Boolean && second is Boolean -> first.compareTo(second)
    first is String && second is String -> first.compareTo(second)
    first is List<*> && second is List<*> -> compareLists(first, second)
    else -> first.toString().compareTo(second.toString())
}

private fun compareLists(first: List<*>, second: List<*>): Int {
    for (index in 0 until minOf(first.size, second.size)) {
        val byElement = compareTied(first[index], second[index])
        if (byElement != 0) return byElement
    }

    return first.size.compareTo(second.size)
}

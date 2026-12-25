package com.pocket_plan.j7_003.data.shoppinglist.sync

import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.pocket_plan.j7_003.App
import com.pocket_plan.j7_003.system_interaction.handler.storage.StorageHandler
import com.pocket_plan.j7_003.system_interaction.handler.storage.StorageId
import java.io.File
import java.util.UUID

/**
 * Stores the sync state.
 *
 * The synced lists are kept in [StorageId.SHOPPING_SYNC], next to the shopping lists, so that they are
 * part of a backup together with the lists they belong to. The clock, and with it the node id, is kept
 * in the no-backup directory: it belongs to this installation and must never be restored onto another
 * one (SYNC_PROTOCOL.md, section 1).
 */
internal object SyncStorage {
    private const val TAG = "PocketSync"
    private const val CLOCK_FILE = "PocketSyncClock.json"

    private val gson = Gson()

    private data class StoredSyncList(
        val listId: String?,
        val localName: String?,
        val cursor: Long?,
        val name: StringFieldDto?,
        val categoryOrder: StringListFieldDto?,
        val items: List<ShoppingItemDto?>?,
        val dirtyItems: List<String?>?,
        val nameDirty: Boolean?,
        val categoryOrderDirty: Boolean?,
        val unsyncedAdds: List<String?>?,
    )

    private data class StoredClock(
        val nodeId: String?,
        val physicalTime: Long?,
        val logicalCounter: Int?,
        val offset: Long?,
        val confirmed: HlcDto?,
    )

    fun loadLists(): List<SyncedList> {
        StorageHandler.createJsonFile(StorageId.SHOPPING_SYNC)
        val json = StorageHandler.readJsonFromFile(
            StorageHandler.files[StorageId.SHOPPING_SYNC],
            fallbackText = "[]"
        )

        val stored: List<StoredSyncList?> = runCatching {
            gson.fromJson<List<StoredSyncList?>>(json, object : TypeToken<List<StoredSyncList?>>() {}.type)
        }.getOrNull() ?: emptyList()

        return stored.mapNotNull { entry ->
            runCatching { entry.toModel() }
                .onFailure { Log.e(TAG, "Dropping unreadable sync state", it) }
                .getOrNull()
        }
    }

    fun saveLists(lists: Collection<SyncedList>) {
        StorageHandler.createJsonFile(StorageId.SHOPPING_SYNC)
        StorageHandler.saveAsJsonToFile(
            StorageHandler.files[StorageId.SHOPPING_SYNC],
            lists.map { it.toStored() }
        )
    }

    fun loadClock(): HybridClock {
        val stored = runCatching {
            gson.fromJson(clockFile().readText(), StoredClock::class.java)
        }.getOrNull()

        val nodeId = stored?.nodeId?.takeIf { NODE_ID.matches(it) }
            ?: return HybridClock(UUID.randomUUID().toString()).also { saveClock(it) }

        return HybridClock(
            nodeId = nodeId,
            lastPhysical = stored.physicalTime ?: 0,
            lastCounter = stored.logicalCounter ?: 0,
            offset = stored.offset ?: 0,
            confirmed = runCatching { stored.confirmed?.toModel() }.getOrNull(),
        )
    }

    fun saveClock(clock: HybridClock) {
        val stored = StoredClock(
            nodeId = clock.nodeId,
            physicalTime = clock.lastPhysical,
            logicalCounter = clock.lastCounter,
            offset = clock.offset,
            confirmed = clock.confirmed?.toDto(),
        )
        StorageHandler.writeTextToFile(clockFile(), gson.toJson(stored), rotateBackup = false)
    }

    private fun clockFile() = File(App.instance.noBackupFilesDir, CLOCK_FILE)

    private val NODE_ID = Regex("[A-Za-z0-9_-]{1,64}")

    private fun StoredSyncList?.toModel(): SyncedList {
        requireNotNull(this) { "Empty entry" }
        val items = LinkedHashMap<String, SyncItem>()
        this.items.orEmpty().forEach { dto ->
            runCatching { dto.toModel() }.getOrNull()?.let { items[it.id] = it }
        }

        return SyncedList(
            listId = requireNotNull(listId) { "Missing list id" },
            localName = requireNotNull(localName) { "Missing local name" },
            cursor = cursor,
            name = name.toRequiredModel(),
            categoryOrder = categoryOrder?.let { runCatching { it.toModel() }.getOrNull() },
            items = items,
            dirtyItems = dirtyItems.orEmpty().filterNotNull().filterTo(LinkedHashSet()) { it in items },
            nameDirty = nameDirty ?: false,
            categoryOrderDirty = categoryOrderDirty ?: false,
            unsyncedAdds = unsyncedAdds.orEmpty().filterNotNull().filterTo(LinkedHashSet()) { it in items },
        )
    }

    private fun SyncedList.toStored() = StoredSyncList(
        listId = listId,
        localName = localName,
        cursor = cursor,
        name = name.toDto(),
        categoryOrder = categoryOrder?.toDto(),
        items = items.values.map { it.toDto() },
        dirtyItems = dirtyItems.toList(),
        nameDirty = nameDirty,
        categoryOrderDirty = categoryOrderDirty,
        unsyncedAdds = unsyncedAdds.toList(),
    )
}

package com.pocket_plan.j7_003.data.shoppinglist.sync

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.pocket_plan.j7_003.data.settings.SettingId
import com.pocket_plan.j7_003.data.settings.SettingsManager
import com.pocket_plan.j7_003.data.shoppinglist.ShoppingList
import com.pocket_plan.j7_003.data.shoppinglist.ShoppingListWrapper
import com.pocket_plan.j7_003.data.shoppinglist.sync.PocketSyncApi.Result
import java.util.concurrent.Executors

/**
 * Syncs shopping lists with a PocketSync server (see SYNC_PROTOCOL.md in the PocketSync repository).
 *
 * Every local change is applied to the local list right away and recorded in the synced state when the
 * list is saved. A sync is started shortly after a change, when the shopping screen is opened, when the
 * server reports a change of the list that is shown, and periodically while the screen is visible. A sync
 * sends what changed locally and merges what the server returns, so nothing ever waits for the network.
 *
 * All state is touched on the main thread only; only the HTTP calls run on background threads.
 */
object ShoppingSync {
    private const val TAG = "PocketSync"
    private const val DEBOUNCE_MS = 1_500L
    private const val POLL_INTERVAL_MS = 30_000L

    /** A list whose changes the server reports is still synced now and then: with every second poll. */
    private const val LIVE_POLL_RATE = 2
    private const val RETRY_DELAY_MS = 1_000L
    private const val MAX_ATTEMPTS = 3
    private const val UI_BUSY_TIMEOUT_MS = 10_000L

    /** Local copies of deleted items are dropped once they are older than the server's default retention. */
    private const val TOMBSTONE_KEEP_MS = 90L * 24 * 60 * 60 * 1000

    enum class Message {
        CONNECTED, SYNCED, NO_SERVER, INVALID_URL, NOT_REACHABLE, UNAUTHORIZED, NOT_POCKET_SYNC, FAILED,
        LIST_GONE, INVALID_CODE, ALREADY_JOINED, JOIN_NOT_FOUND, TOO_MANY_ATTEMPTS,
    }

    /** Implemented by the shopping screen to show what a sync changed. */
    interface Listener {
        fun onListContentChanged(list: ShoppingList)
        fun onListRenamed(oldName: String, newName: String)
        fun onSyncStateChanged()
        fun onMessage(message: Message, listName: String?)
    }

    var listener: Listener? = null

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val executor = Executors.newSingleThreadExecutor()

    private var wrapper: ShoppingListWrapper? = null
    private var lastWrapper: ShoppingListWrapper? = null
    private var clock: HybridClock? = null
    private val lists = LinkedHashMap<String, SyncedList>()

    /** Changes whenever the state is (re)loaded, so that answers to older requests are dropped. */
    private var generation = 0

    private val inFlight = HashSet<String>()
    private val syncAgain = HashSet<String>()

    /** Changes the server reported while a sync of the list was under way, which may already cover them. */
    private val reportedDuringSync = HashMap<String, ListEvent.Changed>()
    private val scheduled = HashMap<String, Runnable>()
    private val pendingProjection = LinkedHashSet<String>()
    private var screenVisible = false
    private var shownList: ShoppingList? = null
    private var pollCount = 0
    private var uiBusySince = 0L
    private var unauthorizedShown = false
    private var applyingRemoteName = false

    /** The local list that is being shared right now, if any. */
    private var sharing: ShoppingList? = null

    private var batchDepth = 0
    private val batchLists = ArrayList<ShoppingList>()

    private val watcher = ListWatcher(deliver = { mainHandler.post(it) }, onEvent = ::onListEvent)

    private val pollRunnable = Runnable {
        if (screenVisible) {
            poll()
            schedulePoll()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle

    /**
     * Loads the sync state and shows it in the lists of [wrapper]. Called whenever the app's shopping
     * lists are (re)loaded.
     */
    fun attach(wrapper: ShoppingListWrapper) {
        reset()
        this.wrapper = wrapper
        lastWrapper = wrapper

        val clock = SyncStorage.loadClock().also { clock = it }
        SyncStorage.loadLists().forEach { state ->
            if (lists.values.none { it.localName == state.localName }) lists[state.listId] = state
        }

        lists.values.toList().forEach { state ->
            // the clock file is not part of backups; never stamp earlier than what is stored
            state.allTimestamps().forEach(clock::observe)

            val list = wrapper.getListByName(state.localName)
            if (list == null) {
                lists.remove(state.listId)
            } else {
                // the synced state is never older than the saved list, see ShoppingList.save()
                SyncListMapper.project(state, list)
            }
        }

        persist()
        wrapper.save()
        if (screenVisible) schedulePoll()
        updateWatch()
    }

    /** Stops syncing and drops the loaded state, e.g. while a backup replaces the save files. */
    fun detach() {
        reset()
        wrapper = null
    }

    /** Loads the state again after [detach], e.g. when importing a backup failed. */
    fun reattach() {
        if (wrapper == null) lastWrapper?.let { attach(it) }
    }

    private fun reset() {
        generation++
        watcher.stop()
        sharing = null
        scheduled.values.forEach(mainHandler::removeCallbacks)
        scheduled.clear()
        mainHandler.removeCallbacks(pollRunnable)
        inFlight.clear()
        syncAgain.clear()
        reportedDuringSync.clear()
        pendingProjection.clear()
        lists.clear()
    }

    /** Called by the shopping screen when it becomes visible or hidden. */
    fun setShoppingScreenVisible(visible: Boolean) {
        screenVisible = visible
        updateWatch()
        if (visible) {
            syncAll()
            schedulePoll()
        } else {
            mainHandler.removeCallbacks(pollRunnable)
            // send what is waiting for its debounce now, the app may be left
            scheduled.keys.toList().forEach { sync(it, userInitiated = false) }
        }
    }

    /** Called by the shopping screen with the list whose tab is selected. */
    fun setShownList(list: ShoppingList) {
        shownList = list
        updateWatch()
    }

    /** Listens to the changes of the list that is on the screen, if it is synced, and to no other. */
    private fun updateWatch() {
        val listId = shownList?.takeIf { screenVisible }?.let(::stateOf)?.listId
        val api = api()
        if (listId == null || api == null) return watcher.stop()
        watcher.watch(listId) { api.listEvents(listId) }
    }

    /**
     * Called while the user drags or swipes in a list. Changes from the server are not shown in the
     * meantime, because the gesture refers to positions in the list.
     */
    fun setUiBusy(busy: Boolean) {
        if (busy) {
            uiBusySince = SystemClock.uptimeMillis()
        } else {
            uiBusySince = 0
            flushPendingProjections()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Queries

    fun isServerConfigured(): Boolean = api() != null

    fun isSynced(localName: String): Boolean = byLocalName(localName) != null

    /** A link with which another device can join the list, or `null` if it is not synced. */
    fun joinLink(localName: String): String? = byLocalName(localName)?.let { api()?.joinLink(it.listId) }

    // ---------------------------------------------------------------------------------------------
    // Hooks for local changes

    /** Called by [ShoppingList.save]: records what changed in a synced list. */
    fun onListSaved(wrapper: ShoppingListWrapper, list: ShoppingList) {
        if (wrapper !== this.wrapper) return
        if (batchDepth > 0) {
            if (batchLists.none { it === list }) batchLists.add(list)
            return
        }
        reconcile(list)
    }

    /**
     * Runs [block] and records the changes it made to synced lists only once at the end. Used where
     * the app changes an item by removing it and adding it again: an edit must only write the fields
     * that changed, not delete and restore the item.
     */
    fun <T> batch(block: () -> T): T {
        batchDepth++
        try {
            return block()
        } finally {
            batchDepth--
            if (batchDepth == 0) {
                val changed = batchLists.toList()
                batchLists.clear()
                if (changed.map { reconcile(it) }.any { it }) wrapper?.save() // keeps new item ids
            }
        }
    }

    /** @return `true` if the synced state of [list] changed. */
    private fun reconcile(list: ShoppingList): Boolean {
        val clock = clock ?: return false
        val state = stateOf(list) ?: return false

        val result = SyncListMapper.reconcile(state, list, clock::next)
        if (result.duplicates) projectSoon(state)
        if (!result.changed) return false

        persist()
        scheduleSync(state.listId)
        return true
    }

    /**
     * Shows [state] in its local list once the operation that is running now is finished. Used where
     * the list must not be changed right away, because it is in the middle of being saved.
     */
    private fun projectSoon(state: SyncedList) {
        val generation = generation
        mainHandler.post {
            if (generation == this.generation && lists[state.listId] === state) projectAndNotify(state)
        }
    }

    /** Called after the user dragged a category to a new position. */
    fun onCategoriesReordered(list: ShoppingList) {
        val clock = clock ?: return
        val state = stateOf(list) ?: return

        if (SyncListMapper.reconcileCategoryOrder(state, list, clock::next)) {
            persist()
            scheduleSync(state.listId)
        }
    }

    fun onListRenamed(wrapper: ShoppingListWrapper, oldName: String, newName: String) {
        if (wrapper !== this.wrapper) return
        val clock = clock ?: return
        val state = byLocalName(oldName) ?: return

        state.localName = newName
        if (!applyingRemoteName) {
            val name = SyncListMapper.syncListName(newName)
            if (name != state.name.value) {
                state.name = SyncField(name, clock.next())
                state.nameDirty = true
                scheduleSync(state.listId)
            }
        }
        persist()
    }

    /** The local list was deleted: stop syncing it. The list stays on the server. */
    fun onListRemoved(wrapper: ShoppingListWrapper, name: String) {
        if (wrapper !== this.wrapper) return
        byLocalName(name)?.let(::unbind)
    }

    // ---------------------------------------------------------------------------------------------
    // User actions

    fun syncNow(localName: String) {
        byLocalName(localName)?.let { sync(it.listId, userInitiated = true) }
    }

    fun syncAll() {
        lists.keys.toList().forEach { sync(it, userInitiated = false) }
    }

    /** Stops syncing a list on this device. The list stays as a local list. */
    fun stopSync(localName: String) {
        byLocalName(localName)?.let(::unbind)
    }

    /**
     * Shares a local list: creates it on the server and starts syncing it.
     *
     * @param onDone Gets whether the list is shared now. If sharing failed, a message was shown.
     */
    fun share(localName: String, onDone: (Boolean) -> Unit) {
        val wrapper = wrapper
        val clock = clock
        val list = wrapper?.getListByName(localName)
        if (wrapper == null || clock == null || list == null) return onDone(false)
        if (isSynced(localName)) return onDone(true)
        if (sharing != null) return onDone(false)
        val api = api() ?: return onDone(false).also { message(Message.NO_SERVER, localName) }

        val state = SyncListMapper.createState(SyncListMapper.newId(), localName, list, clock::next)
        wrapper.save() // keeps the new item ids
        persist()

        sharing = list
        sendShare(api, state, list, attempt = 1) { shared ->
            sharing = null
            onDone(shared)
        }
    }

    private fun sendShare(
        api: PocketSyncApi,
        state: SyncedList,
        list: ShoppingList,
        attempt: Int,
        onDone: (Boolean) -> Unit
    ) {
        val sent = Sent.of(state)
        val body = NewShoppingListDto(
            name = state.name.toDto(),
            categoryOrder = state.categoryOrder?.toDto(),
            items = sent.items.values.map { it.toDto() },
        )

        execute({ api.shareList(state.listId, body) }) { result, t0, t1 ->
            val wrapper = wrapper
            val localName = wrapper?.nameOf(list)
            if (wrapper == null || localName == null) return@execute onDone(false)

            when (result) {
                is Result.Success -> {
                    state.localName = localName
                    lists[state.listId] = state
                    val applied = applyResponse(state, result.body, sent, t0, t1)

                    // the user may have changed the list while the request was under way
                    val clock = clock!!
                    val reconciled = SyncListMapper.reconcile(state, list, clock::next)
                    val name = SyncListMapper.syncListName(localName)
                    if (name != state.name.value) {
                        state.name = SyncField(name, clock.next())
                        state.nameDirty = true
                    }

                    persist()
                    if (applied.contentChanged || reconciled.duplicates) projectAndNotify(state)
                    if (state.hasChanges()) scheduleSync(state.listId)
                    notifySyncStateChanged()
                    onDone(true)
                }

                is Result.Failure -> {
                    val retry = when {
                        attempt >= MAX_ATTEMPTS -> false
                        result.isError(422, "CLOCK_AHEAD") && result.error?.serverTime != null -> {
                            correctClock(result.error.serverTime, t0, t1, state)
                            sendShare(api, state, list, attempt + 1, onDone)
                            true
                        }
                        result.status == 503 -> {
                            later { sendShare(api, state, list, attempt + 1, onDone) }
                            true
                        }
                        else -> false
                    }
                    if (!retry) {
                        reportFailure(result, userInitiated = true, localName)
                        onDone(false)
                    }
                }

                is Result.NetworkError -> {
                    Log.w(TAG, "Sharing failed", result.cause)
                    message(Message.NOT_REACHABLE, localName)
                    onDone(false)
                }

                is Result.InvalidResponse -> {
                    Log.w(TAG, "Invalid answer to share", result.cause)
                    message(Message.NOT_POCKET_SYNC, localName)
                    onDone(false)
                }
            }
        }
    }

    /**
     * Gets the code people can tell each other to join a synced list. Codes expire, so this has to be
     * called whenever one is shown.
     *
     * @param onDone Gets the code, or `null` if there is none (a message was shown then).
     */
    fun loadShareCode(localName: String, onDone: (ShareCode?) -> Unit) {
        val state = byLocalName(localName) ?: return onDone(null)
        val api = api() ?: return onDone(null).also { message(Message.NO_SERVER, localName) }

        execute({ api.getShareCode(state.listId) }) { result, _, _ ->
            when (result) {
                is Result.Success -> return@execute onDone(result.body)

                is Result.Failure -> {
                    if (result.isError(404, "LIST_NOT_FOUND")) {
                        // deleted on the server, which a sync handles
                        sync(state.listId, userInitiated = true)
                    } else {
                        reportFailure(result, userInitiated = true, state.localName)
                    }
                }

                is Result.NetworkError -> {
                    Log.w(TAG, "Getting a share code failed", result.cause)
                    message(Message.NOT_REACHABLE, state.localName)
                }

                is Result.InvalidResponse -> {
                    Log.w(TAG, "Invalid answer to the request for a share code", result.cause)
                    message(Message.NOT_POCKET_SYNC, state.localName)
                }
            }
            onDone(null)
        }
    }

    /**
     * Joins a list another device shared: fetches it and adds it as a new local list.
     *
     * @param input What the user entered, see [JoinTarget.parse].
     * @param onDone Gets the name of the new local list, or `null` if joining failed (a message was
     * shown then).
     */
    fun join(input: String, onDone: (String?) -> Unit) {
        when (val target = JoinTarget.parse(input)) {
            is JoinTarget.ByListId -> joinById(target.listId, onDone)
            is JoinTarget.ByShareCode -> joinByCode(target.digits, onDone)
            null -> onDone(null).also { message(Message.INVALID_CODE, null) }
        }
    }

    private fun joinByCode(digits: String, onDone: (String?) -> Unit) {
        val api = api() ?: return onDone(null).also { message(Message.NO_SERVER, null) }

        execute({ api.findListId(digits) }) { result, _, _ ->
            if (result is Result.Success) joinById(result.body, onDone) else reportJoinFailure(result, onDone)
        }
    }

    private fun joinById(listId: String, onDone: (String?) -> Unit) {
        lists[listId]?.let { return onDone(null).also { _ -> message(Message.ALREADY_JOINED, it.localName) } }
        val api = api() ?: return onDone(null).also { message(Message.NO_SERVER, null) }

        execute({ api.syncList(listId, SyncRequestDto(null, null, null, emptyList())) }) { result, t0, t1 ->
            val wrapper = wrapper ?: return@execute onDone(null)

            when (result) {
                is Result.Success -> {
                    lists[listId]?.let {
                        message(Message.ALREADY_JOINED, it.localName)
                        return@execute onDone(null)
                    }

                    val response = result.body
                    val localName = uniqueLocalName(response.name.value, except = null)
                    wrapper.add(localName)
                    val list = wrapper.getListByName(localName) ?: return@execute onDone(null)

                    val state = SyncedList(listId, localName, null, response.name, null)
                    lists[listId] = state
                    applyResponse(state, response, Sent.NOTHING, t0, t1)
                    SyncListMapper.project(state, list)
                    persist()
                    wrapper.save()

                    notifySyncStateChanged()
                    onDone(localName)
                }

                else -> reportJoinFailure(result, onDone)
            }
        }
    }

    private fun reportJoinFailure(result: Result<*>, onDone: (String?) -> Unit) {
        when (result) {
            is Result.Success -> Unit

            is Result.Failure -> when {
                result.isError(404, "LIST_NOT_FOUND") || result.isError(404, "SHARE_CODE_NOT_FOUND") ->
                    message(Message.JOIN_NOT_FOUND, null)

                result.isError(429, "TOO_MANY_ATTEMPTS") -> message(Message.TOO_MANY_ATTEMPTS, null)

                else -> reportFailure(result, userInitiated = true, null)
            }

            is Result.NetworkError -> {
                Log.w(TAG, "Joining failed", result.cause)
                message(Message.NOT_REACHABLE, null)
            }

            is Result.InvalidResponse -> {
                Log.w(TAG, "Invalid answer to join", result.cause)
                message(Message.NOT_POCKET_SYNC, null)
            }
        }
        onDone(null)
    }

    /**
     * Deletes a synced list on the server, for every device. The local list is left alone; the caller
     * removes it once [onDone] reports success.
     */
    fun deleteForEveryone(localName: String, onDone: (Boolean) -> Unit) {
        val state = byLocalName(localName) ?: return onDone(true)
        val api = api() ?: return onDone(false).also { message(Message.NO_SERVER, localName) }

        execute({ api.deleteList(state.listId) }) { result, _, _ ->
            val deleted = result is Result.Success ||
                (result is Result.Failure && result.isError(404, "LIST_NOT_FOUND"))

            if (deleted) {
                if (lists[state.listId] === state) unbind(state)
            } else {
                when (result) {
                    is Result.Failure -> reportFailure(result, userInitiated = true, localName)
                    is Result.NetworkError -> message(Message.NOT_REACHABLE, localName)
                    else -> message(Message.FAILED, localName)
                }
            }
            onDone(deleted)
        }
    }

    /**
     * Checks the configured server and access token by syncing a list that cannot exist: a PocketSync
     * server answers `404 LIST_NOT_FOUND` if the token is accepted.
     */
    fun testConnection(onDone: (Message) -> Unit) {
        val setting = SettingsManager.getSetting(SettingId.SYNC_SERVER_URL) as String
        val api = api() ?: return onDone(if (setting.isBlank()) Message.NO_SERVER else Message.INVALID_URL)
        unauthorizedShown = false

        execute({ api.syncList(SyncListMapper.newId(), SyncRequestDto(null, null, null, emptyList())) }) { result, _, _ ->
            val outcome = when (result) {
                is Result.Failure -> when {
                    result.isError(404, "LIST_NOT_FOUND") -> Message.CONNECTED
                    result.status == 401 -> Message.UNAUTHORIZED
                    else -> Message.NOT_POCKET_SYNC
                }
                is Result.NetworkError -> Message.NOT_REACHABLE.also { Log.w(TAG, "Test failed", result.cause) }
                else -> Message.NOT_POCKET_SYNC
            }
            if (outcome == Message.CONNECTED) syncAll()
            onDone(outcome)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Syncing

    /** The server reported something about a list. That is only a hint to sync it. */
    private fun onListEvent(listId: String, event: ListEvent) {
        val state = lists[listId] ?: return

        if (event is ListEvent.Changed) {
            if (listId in inFlight) {
                // often the change that is just being sent: compare once the answer is there
                reportedDuringSync[listId] = event
                return
            }
            if (state.isUpToDate(event)) return
        }
        sync(listId, userInitiated = false)
    }

    private fun poll() {
        pollCount++
        val live = watcher.liveListId.takeIf { pollCount % LIVE_POLL_RATE != 0 }
        lists.values
            .filter { it.listId != live || it.hasChanges() }
            .forEach { sync(it.listId, userInitiated = false) }
    }

    private fun sync(listId: String, userInitiated: Boolean, attempt: Int = 1) {
        val state = lists[listId] ?: return
        val api = api() ?: run {
            if (userInitiated) message(Message.NO_SERVER, state.localName)
            return
        }

        cancelScheduled(listId)
        if (!inFlight.add(listId)) {
            syncAgain.add(listId)
            return
        }

        state.dirtyItems.retainAll(state.items.keys)
        val sent = Sent.of(state)
        val body = SyncRequestDto(
            since = state.cursor,
            name = sent.name?.toDto(),
            categoryOrder = sent.categoryOrder?.toDto(),
            items = sent.items.values.map { it.toDto() },
        )

        execute({ api.syncList(listId, body) }) { result, t0, t1 ->
            inFlight.remove(listId)
            if (lists[listId] !== state) return@execute // no longer synced
            val again = syncAgain.remove(listId)

            val startedAnother = when (result) {
                is Result.Success -> {
                    val cursorBefore = state.cursor
                    val applied = applyResponse(state, result.body, sent, t0, t1)
                    // a poll that brought nothing new does not need to be written
                    if (applied.contentChanged || applied.nameChanged || sent.isNotEmpty() ||
                        state.cursor != cursorBefore
                    ) {
                        persist()
                    }
                    if (applied.contentChanged) projectAndNotify(state)
                    if (applied.nameChanged) applyRemoteName(state)
                    if (userInitiated) message(Message.SYNCED, state.localName)
                    false
                }

                is Result.Failure -> handleSyncFailure(state, result, t0, t1, userInitiated, attempt)

                is Result.NetworkError -> {
                    Log.i(TAG, "Sync of $listId failed: ${result.cause}")
                    if (userInitiated) message(Message.NOT_REACHABLE, state.localName)
                    false
                }

                is Result.InvalidResponse -> {
                    Log.w(TAG, "Invalid answer to sync of $listId", result.cause)
                    if (userInitiated) message(Message.NOT_POCKET_SYNC, state.localName)
                    false
                }
            }

            if (startedAnother) return@execute
            val missed = reportedDuringSync.remove(listId)?.let { !state.isUpToDate(it) } ?: false
            if (again || missed) sync(listId, userInitiated = false)
        }
    }

    /** @return `true` if another request for this list was started. */
    private fun handleSyncFailure(
        state: SyncedList,
        failure: Result.Failure,
        t0: Long,
        t1: Long,
        userInitiated: Boolean,
        attempt: Int
    ): Boolean {
        val listId = state.listId

        when {
            failure.isError(404, "LIST_NOT_FOUND") -> {
                // deleted on the server: stop syncing, keep the local copy
                val name = state.localName
                unbind(state)
                message(Message.LIST_GONE, name)
            }

            failure.isError(409, "RESYNC_REQUIRED") -> {
                resync(state, userInitiated)
                return true
            }

            failure.isError(422, "CLOCK_AHEAD") && failure.error?.serverTime != null && attempt < MAX_ATTEMPTS -> {
                correctClock(failure.error.serverTime, t0, t1)
                sync(listId, userInitiated, attempt + 1)
                return true
            }

            failure.status == 503 && attempt < MAX_ATTEMPTS -> {
                later { sync(listId, userInitiated, attempt + 1) }
                return true
            }

            else -> reportFailure(failure, userInitiated, state.localName)
        }
        return false
    }

    /**
     * The server cannot tell this device which items were deleted since its cursor
     * (SYNC_PROTOCOL.md, section 7): fetch the whole list, drop what the server no longer has unless it
     * was added here and never synced, and then sync as usual.
     */
    private fun resync(state: SyncedList, userInitiated: Boolean) {
        val api = api() ?: return
        val listId = state.listId
        if (!inFlight.add(listId)) {
            syncAgain.add(listId)
            return
        }

        execute({ api.syncList(listId, SyncRequestDto(null, null, null, emptyList())) }) { result, t0, t1 ->
            inFlight.remove(listId)
            if (lists[listId] !== state) return@execute
            syncAgain.remove(listId)

            when (result) {
                is Result.Success -> {
                    val remoteIds = result.body.items.mapTo(HashSet()) { it.id }
                    state.items.keys.toList().forEach { id ->
                        if (id !in remoteIds && id !in state.unsyncedAdds) {
                            state.items.remove(id)
                            state.dirtyItems.remove(id)
                        }
                    }

                    val applied = applyResponse(state, result.body, Sent.NOTHING, t0, t1)
                    persist()
                    projectAndNotify(state)
                    if (applied.nameChanged) applyRemoteName(state)
                    sync(listId, userInitiated)
                }

                is Result.Failure -> {
                    if (result.isError(404, "LIST_NOT_FOUND")) {
                        val name = state.localName
                        unbind(state)
                        message(Message.LIST_GONE, name)
                    } else {
                        reportFailure(result, userInitiated, state.localName)
                    }
                }

                is Result.NetworkError -> if (userInitiated) message(Message.NOT_REACHABLE, state.localName)

                is Result.InvalidResponse -> if (userInitiated) message(Message.NOT_POCKET_SYNC, state.localName)
            }
        }
    }

    private class Applied(val contentChanged: Boolean, val nameChanged: Boolean)

    /**
     * Merges an answer of the server into [state] (SYNC_PROTOCOL.md, section 5). What was [sent] is no
     * longer pending, unless it was changed again while the request was under way.
     */
    private fun applyResponse(state: SyncedList, response: SyncResponse, sent: Sent, t0: Long, t1: Long): Applied {
        val clock = clock!!
        clock.offset = response.serverTime - (t0 + t1) / 2

        sent.items.forEach { (id, item) ->
            state.unsyncedAdds.remove(id)
            if (state.items[id] == item) state.dirtyItems.remove(id)
            item.timestamps().forEach(clock::confirm)
        }
        sent.name?.let {
            if (state.name == it) state.nameDirty = false
            clock.confirm(it.hlc)
        }
        sent.categoryOrder?.let {
            if (state.categoryOrder == it) state.categoryOrderDirty = false
            clock.confirm(it.hlc)
        }

        var contentChanged = false
        response.items.forEach { remote ->
            val local = state.items[remote.id]
            val merged = local?.merge(remote) ?: remote
            if (merged != local) {
                state.items[remote.id] = merged
                contentChanged = true
            }
        }

        response.categoryOrder?.let { remote ->
            val merged = state.categoryOrder?.merge(remote) ?: remote
            if (merged != state.categoryOrder) {
                state.categoryOrder = merged
                contentChanged = true
            }
        }

        val mergedName = state.name.merge(response.name)
        val nameChanged = mergedName != state.name
        state.name = mergedName

        response.allTimestamps().forEach(clock::confirm)
        state.cursor = response.cursor
        dropOldTombstones(state, response.serverTime)

        return Applied(contentChanged, nameChanged)
    }

    /**
     * The server refused timestamps as too far ahead of its time (SYNC_PROTOCOL.md, section 6): correct
     * the offset to the server's time and give the pending writes new timestamps.
     */
    private fun correctClock(serverTime: Long, t0: Long, t1: Long, extra: SyncedList? = null) {
        val clock = clock ?: return
        clock.offset = serverTime - (t0 + t1) / 2
        clock.rewind()
        val now = clock.now()

        (lists.values + listOfNotNull(extra)).distinct().forEach { state ->
            state.dirtyItems.forEach { id ->
                state.items[id]?.let { state.items[id] = it.restampAhead(clock.nodeId, now, clock::next) }
            }
            if (state.nameDirty && state.name.isAhead(clock.nodeId, now)) {
                state.name = state.name.copy(hlc = clock.next())
            }
            state.categoryOrder?.let {
                if (state.categoryOrderDirty && it.isAhead(clock.nodeId, now)) {
                    state.categoryOrder = it.copy(hlc = clock.next())
                }
            }
        }
        persist()
    }

    private fun SyncField<*>.isAhead(nodeId: String, now: Long) =
        hlc.nodeId == nodeId && hlc.physicalTime > now

    private fun dropOldTombstones(state: SyncedList, serverTime: Long) {
        val limit = serverTime - TOMBSTONE_KEEP_MS
        state.items.values
            .filter { it.deleted.value && it.deleted.hlc.physicalTime < limit && it.id !in state.dirtyItems }
            .forEach {
                state.items.remove(it.id)
                state.unsyncedAdds.remove(it.id)
            }
    }

    // ---------------------------------------------------------------------------------------------
    // Applying remote changes to the local lists

    private fun projectAndNotify(state: SyncedList) {
        if (isUiBusy()) {
            pendingProjection.add(state.listId)
            return
        }
        pendingProjection.remove(state.listId)

        val wrapper = wrapper ?: return
        val list = wrapper.getListByName(state.localName) ?: return
        SyncListMapper.project(state, list)
        wrapper.save()
        listener?.onListContentChanged(list)

        flushPendingProjections()
    }

    private fun flushPendingProjections() {
        if (isUiBusy()) return
        pendingProjection.toList().forEach { id ->
            pendingProjection.remove(id)
            lists[id]?.let(::projectAndNotify)
        }
    }

    private fun isUiBusy() =
        uiBusySince != 0L && SystemClock.uptimeMillis() - uiBusySince < UI_BUSY_TIMEOUT_MS

    /** Another device renamed the list: rename the local list too. */
    private fun applyRemoteName(state: SyncedList) {
        val wrapper = wrapper ?: return
        val list = wrapper.getListByName(state.localName) ?: return
        if (SyncListMapper.syncListName(state.localName) == state.name.value) return

        val oldName = state.localName
        val newName = uniqueLocalName(state.name.value, except = list)
        if (newName == oldName) return

        applyingRemoteName = true
        try {
            wrapper.rename(oldName, newName)
        } finally {
            applyingRemoteName = false
        }
        listener?.onListRenamed(oldName, newName)
    }

    /** [base], or [base] with a number appended if another local list already has that name. */
    private fun uniqueLocalName(base: String, except: ShoppingList?): String {
        val wrapper = wrapper ?: return base
        val name = base.trim().ifEmpty { "?" }

        fun taken(candidate: String) =
            wrapper.any { it.second !== except && it.first.equals(candidate, ignoreCase = true) }

        if (!taken(name)) return name
        var number = 2
        while (taken("$name ($number)")) number++
        return "$name ($number)"
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers

    /** What a request carried, to tell afterwards which changes the server has. */
    private class Sent(
        val items: Map<String, SyncItem>,
        val name: SyncField<String>?,
        val categoryOrder: SyncField<List<String>>?,
    ) {
        fun isNotEmpty() = items.isNotEmpty() || name != null || categoryOrder != null

        companion object {
            val NOTHING = Sent(emptyMap(), null, null)

            fun of(state: SyncedList) = Sent(
                items = state.dirtyItems.mapNotNull { id -> state.items[id]?.let { id to it } }.toMap(),
                name = state.name.takeIf { state.nameDirty },
                categoryOrder = state.categoryOrder.takeIf { state.categoryOrderDirty },
            )
        }
    }

    private fun Result.Failure.isError(status: Int, code: String) =
        this.status == status && error?.error == code

    private fun reportFailure(failure: Result.Failure, userInitiated: Boolean, listName: String?) {
        Log.w(TAG, "Request failed with ${failure.status} ${failure.error?.error}: ${failure.error?.message}")
        when {
            failure.status == 401 -> {
                if (userInitiated || !unauthorizedShown) {
                    unauthorizedShown = true
                    message(Message.UNAUTHORIZED, listName)
                }
            }
            failure.error == null && failure.status != 503 -> {
                if (userInitiated) message(Message.NOT_POCKET_SYNC, listName)
            }
            userInitiated -> message(Message.FAILED, listName)
        }
    }

    private fun unbind(state: SyncedList) {
        lists.remove(state.listId)
        cancelScheduled(state.listId)
        pendingProjection.remove(state.listId)
        syncAgain.remove(state.listId)
        reportedDuringSync.remove(state.listId)
        persist()
        notifySyncStateChanged()
    }

    /** Lists were added to or removed from the synced ones. */
    private fun notifySyncStateChanged() {
        updateWatch()
        listener?.onSyncStateChanged()
    }

    private fun byLocalName(name: String): SyncedList? = lists.values.firstOrNull { it.localName == name }

    private fun stateOf(list: ShoppingList): SyncedList? = wrapper?.nameOf(list)?.let(::byLocalName)

    private fun scheduleSync(listId: String) {
        cancelScheduled(listId)
        val runnable = Runnable {
            scheduled.remove(listId)
            sync(listId, userInitiated = false)
        }
        scheduled[listId] = runnable
        mainHandler.postDelayed(runnable, DEBOUNCE_MS)
    }

    private fun cancelScheduled(listId: String) {
        scheduled.remove(listId)?.let(mainHandler::removeCallbacks)
    }

    private fun schedulePoll() {
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
    }

    private fun later(action: () -> Unit) {
        val generation = generation
        mainHandler.postDelayed({ if (generation == this.generation) action() }, RETRY_DELAY_MS)
    }

    /**
     * Runs [call] on the network thread and hands its result, together with the device time before
     * and after the call, to [onResult] on the main thread, unless the state was reloaded meanwhile.
     */
    private fun <T> execute(call: () -> T, onResult: (T, Long, Long) -> Unit) {
        val generation = generation
        executor.execute {
            val t0 = System.currentTimeMillis()
            val result = call()
            val t1 = System.currentTimeMillis()
            mainHandler.post { if (generation == this.generation) onResult(result, t0, t1) }
        }
    }

    private fun message(message: Message, listName: String?) {
        listener?.onMessage(message, listName)
    }

    private fun persist() {
        try {
            SyncStorage.saveLists(lists.values)
            clock?.let(SyncStorage::saveClock)
        } catch (e: Exception) {
            Log.e(TAG, "Could not save the sync state", e)
        }
    }

    private fun api(): PocketSyncApi? {
        val url = PocketSyncApi.normalizeBaseUrl(SettingsManager.getSetting(SettingId.SYNC_SERVER_URL) as String)
            ?: return null
        val token = (SettingsManager.getSetting(SettingId.SYNC_API_TOKEN) as String).trim().ifEmpty { null }
        return PocketSyncApi(url, token)
    }
}

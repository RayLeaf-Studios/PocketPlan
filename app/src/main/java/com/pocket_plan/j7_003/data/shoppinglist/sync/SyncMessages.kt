package com.pocket_plan.j7_003.data.shoppinglist.sync

import android.content.Context
import com.pocket_plan.j7_003.R
import com.pocket_plan.j7_003.data.shoppinglist.sync.ShoppingSync.Message

object SyncMessages {

    fun text(context: Context, message: Message, listName: String?): String = when (message) {
        Message.CONNECTED -> context.getString(R.string.syncConnected)
        Message.SYNCED -> context.getString(R.string.syncSynced)
        Message.NO_SERVER -> context.getString(R.string.syncNoServer)
        Message.INVALID_URL -> context.getString(R.string.syncInvalidUrl)
        Message.NOT_REACHABLE -> context.getString(R.string.syncNotReachable)
        Message.UNAUTHORIZED -> context.getString(R.string.syncUnauthorized)
        Message.NOT_POCKET_SYNC -> context.getString(R.string.syncNotPocketSync)
        Message.FAILED -> context.getString(R.string.syncFailed)
        Message.LIST_GONE -> context.getString(R.string.syncListGone, listName ?: "")
        Message.INVALID_CODE -> context.getString(R.string.syncInvalidCode)
        Message.ALREADY_JOINED -> context.getString(R.string.syncAlreadyJoined, listName ?: "")
        Message.JOIN_NOT_FOUND -> context.getString(R.string.syncJoinNotFound)
        Message.TOO_MANY_ATTEMPTS -> context.getString(R.string.syncTooManyAttempts)
    }
}

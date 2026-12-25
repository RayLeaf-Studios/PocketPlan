package com.pocket_plan.j7_003.data.shoppinglist.sync

/**
 * Eight digits people can tell each other to share a list (SYNC_PROTOCOL.md, section 11).
 *
 * @property digits The digits without any grouping. They can start with zeros.
 * @property expiresAt When the code stops working, in milliseconds since the epoch.
 */
data class ShareCode(val digits: String, val expiresAt: Long) {

    /** The code the way it is told: in two groups of four digits. */
    fun formatted() = "${digits.take(4)} ${digits.drop(4)}"
}

/** What a user entered to join a list. */
sealed class JoinTarget {
    data class ByListId(val listId: String) : JoinTarget()

    /** The server knows which list the code stands for. */
    data class ByShareCode(val digits: String) : JoinTarget()

    companion object {
        private val LIST_ID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
        private val SHARE_CODE = Regex("[0-9]{8}")

        /** Everything people put between the digits of a code when they write it down. */
        private val SEPARATORS = Regex("[\\s\\u00a0.\\-\u2013]")

        /**
         * Accepts a share code however its digits are grouped, a link, a whole message with a link in it,
         * and a bare list id, which earlier versions of the app shared.
         *
         * @return `null` if [input] is none of these.
         */
        fun parse(input: String): JoinTarget? {
            LIST_ID.find(input.lowercase())?.let { return ByListId(it.value) }

            val digits = input.replace(SEPARATORS, "")
            return if (SHARE_CODE.matches(digits)) ByShareCode(digits) else null
        }

        internal fun isListId(text: String) = LIST_ID.matches(text)

        internal fun isShareCode(text: String) = SHARE_CODE.matches(text)
    }
}

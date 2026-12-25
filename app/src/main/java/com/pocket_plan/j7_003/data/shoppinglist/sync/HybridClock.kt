package com.pocket_plan.j7_003.data.shoppinglist.sync

/**
 * The hybrid logical clock of this installation (SYNC_PROTOCOL.md, section 3).
 *
 * @property nodeId Identifies this installation. It is created once per installation and never part of a
 * backup, so two devices restored from the same backup never share one.
 * @property lastPhysical The `physicalTime` of the last timestamp this clock issued or advanced to.
 * @property lastCounter The `logicalCounter` of that timestamp.
 * @property offset The difference between the server's time and this device's wall clock, in ms.
 * @property confirmed The greatest timestamp the server is known to hold, either because it returned it
 * or because it accepted it. The clock never goes back behind it, not even after a clock correction.
 */
class HybridClock(
    val nodeId: String,
    var lastPhysical: Long = 0,
    var lastCounter: Int = 0,
    var offset: Long = 0,
    var confirmed: Hlc? = null,
    private val wallClock: () -> Long = System::currentTimeMillis,
) {

    /** The current time in ms, corrected by the known offset to the server's time. */
    fun now(): Long = wallClock() + offset

    /** Creates the timestamp for a local write. Every call returns a greater timestamp than the last. */
    fun next(): Hlc {
        val now = now()
        if (now > lastPhysical) {
            lastPhysical = now
            lastCounter = 0
        } else {
            lastCounter++
        }
        return Hlc(lastPhysical, lastCounter, nodeId)
    }

    /** Makes sure the next timestamp is later than [hlc], which was seen from elsewhere. */
    fun observe(hlc: Hlc) {
        if (hlc.physicalTime > lastPhysical ||
            (hlc.physicalTime == lastPhysical && hlc.logicalCounter > lastCounter)
        ) {
            lastPhysical = hlc.physicalTime
            lastCounter = hlc.logicalCounter
        }
    }

    /** Records that the server holds [hlc]. */
    fun confirm(hlc: Hlc) {
        observe(hlc)
        if (confirmed.let { it == null || hlc > it }) confirmed = hlc
    }

    /**
     * Sets the clock back to the last confirmed timestamp. Used after the server refused timestamps that
     * were too far ahead of its time: together with a corrected [offset], the next timestamps are close
     * to the server's time again, but still later than anything the server already holds.
     */
    fun rewind() {
        lastPhysical = confirmed?.physicalTime ?: 0
        lastCounter = confirmed?.logicalCounter ?: 0
    }
}

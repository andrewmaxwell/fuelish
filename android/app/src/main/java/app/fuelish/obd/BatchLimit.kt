package app.fuelish.obd

/**
 * How many PIDs one request may ask for on an adapter, learned from its stalls and kept across drives.
 *
 * Every MX+ stall on the Civic from Nov 21 to Dec 8 (14 on 39 drives) came on a 5–6-PID request,
 * whose answer runs to several CAN frames, often from two ECUs at once: the adapter sent part of it
 * and then nothing, and the link took ~20 s to come back (Bluetooth's own timeout for a dead link,
 * which the app can't shorten). Nearly every request asks for 6, so that alone doesn't prove size is
 * the cause; this finds out while costing little. Each stall asks for one PID fewer from then on,
 * down to [MIN]; [RAISE_AFTER] drives in a row read without a stall allow one more again, back to no
 * limit at [MAX]. [cap] 0 means no limit.
 */
class BatchLimit(var cap: Int = 0, var cleanDrives: Int = 0) {
    /** A stall while asking for [asked] PIDs per request. Returns the new cap. */
    fun afterStall(asked: Int): Int {
        cleanDrives = 0
        val from = if (cap > 0) minOf(cap, asked) else asked
        val to = maxOf(MIN, from - 1)
        if (to < from) cap = to
        return cap
    }

    /** A drive ended. Only one that read the car without a stall counts toward raising the cap. */
    fun afterDrive(polled: Boolean, stalls: Int) {
        if (!polled || stalls > 0) return
        cleanDrives++
        if (cap > 0 && cleanDrives >= RAISE_AFTER) {
            cap = if (cap + 1 >= MAX) 0 else cap + 1
            cleanDrives = 0
        }
    }

    companion object {
        const val MIN = 3
        /** The most the benchmark tries. */
        const val MAX = 6
        const val RAISE_AFTER = 10
    }
}

package app.fuelish.obd

import org.json.JSONArray
import org.json.JSONObject

/**
 * What an adapter's last full start found about its car, kept so the next drive starts reading the
 * engine at once. Before, every drive spent ~5 s with the adapter searching protocols (ATSP0, the
 * Civic's CAN 29/500 comes after the older ones) and ~4.5 s benchmarking request shapes, so engine
 * data began ~17 s in (median, Nov 21–Dec 8) while the car was usually moving by ~6 s.
 *
 * Next time the adapter is told to try [protocol] first (`ATSP A<n>`: still auto, so another car is
 * found), and when discovery shows the same car (same engine ECU and PIDs) the benchmark's
 * [engineOnly] and [batch] are used as they are. The benchmark runs again every [REBENCH_AFTER]
 * drives, or as soon as the car looks different.
 */
data class ObdProfile(
    val protocol: Int,
    val mainEcu: String,
    val supported: Set<Int>,
    val engineOnly: Boolean,
    val batch: Int,
    /** Drives that reused this benchmark. */
    val uses: Int = 0,
) {
    fun sameCar(protocol: Int, mainEcu: String, supported: Set<Int>) =
        protocol == this.protocol && mainEcu == this.mainEcu && supported == this.supported

    fun toJson(): String = JSONObject()
        .put("protocol", protocol).put("mainEcu", mainEcu).put("supported", JSONArray(supported.sorted()))
        .put("engineOnly", engineOnly).put("batch", batch).put("uses", uses).toString()

    companion object {
        const val REBENCH_AFTER = 20

        fun parse(s: String?): ObdProfile? = runCatching {
            val o = JSONObject(s ?: return null)
            val a = o.getJSONArray("supported")
            ObdProfile(
                o.getInt("protocol"), o.getString("mainEcu"), (0 until a.length()).map { a.getInt(it) }.toSet(),
                o.getBoolean("engineOnly"), o.getInt("batch"), o.optInt("uses", 0),
            ).takeIf { it.protocol in 1..0xC && it.batch >= 1 }
        }.getOrNull()
    }
}

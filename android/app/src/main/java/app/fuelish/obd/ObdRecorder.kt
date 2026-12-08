package app.fuelish.obd

import app.fuelish.Config
import app.fuelish.record.JsonLine
import app.fuelish.record.RecordSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

data class ObdStatus(
    val state: String = "off",
    val detail: String = "",
    val adapter: String = "",
    val protocol: String = "",
    val vin: String = "",
    val supportedPids: Int = 0,
    val maxBatch: Int = 0,
    val requestsPerSec: Double = 0.0,
    val meanLatencyMs: Double = 0.0,
    val adapterVolts: String = "",
    val values: Map<String, String> = emptyMap(),
    /** The engine ECU's latest value per field, as numbers (for the drive's spoken warnings and summary). */
    val numbers: Map<String, Double> = emptyMap(),
)

/**
 * Talks to the adapter on its own thread: connect, initialise, discover what the car
 * supports, benchmark request shapes, then poll until stopped. Every exchange is recorded
 * raw (`obd_raw`) as well as decoded (`obd`). Disconnects and an unresponsive car (ignition
 * off) are retried forever with backoff; phone recording never depends on this.
 *
 * The MX+ link sometimes stalls mid-reply (a few drives in ten, often in the first minute): nothing
 * more comes back, and in 39 recorded drives the same connection never answered again. So two
 * timeouts in a row reconnect at once, and the new connection picks up with what this recording
 * already found (protocol, PIDs, request size, addressing) instead of searching and benchmarking
 * again, which took ~9 s of the ~35 s each stall cost. Each stall also asks for fewer PIDs per
 * request from then on ([limit], kept across drives through [onLimitChanged]).
 */
class ObdRecorder(
    private val cfg: JSONObject,
    private val connect: () -> ObdTransport,
    private val sink: RecordSink,
    private val nanoTime: () -> Long,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    /** This adapter's PIDs-per-request limit from earlier stalls; lowered here when it stalls again. */
    val limit: BatchLimit = BatchLimit(),
    private val onLimitChanged: (BatchLimit) -> Unit = {},
    /** What this adapter's last full start found (see [ObdProfile]); null on a first start. */
    private var profile: ObdProfile? = null,
    private val onProfile: (ObdProfile) -> Unit = {},
) {
    @Volatile var status = ObdStatus()
        private set
    @Volatile private var running = false
    private var thread: Thread? = null
    private var transport: ObdTransport? = null

    /** Stalls in this recording, and whether it polled the car at all (for [BatchLimit.afterDrive] at stop). */
    @Volatile var stalls = 0
        private set
    @Volatile var polled = false
        private set
    /** PIDs in the benchmark request that stalled (0: it was polling, asking for up to [maxBatch]). */
    private var benchAsked = 0

    /** Snapshot for recording metadata; written from the OBD thread, read at stop. */
    val summary = JSONObject()

    private var protocol = 0
    private var supported = sortedSetOf<Int>()
    private var maxBatch = 1
    /** The engine ECU: its values (not the transmission's duplicates) go into the engine summary. */
    private var mainEcu = ""
    /** Supported PIDs per ECU header, from discovery. */
    private var ecuPids = mapOf<String, Set<Int>>()
    /** True while requests go to the engine ECU alone (physical addressing) instead of every ECU. */
    private var engineOnly = false
    /** What discovery and the benchmark settled on in this recording, to resume with after a reconnect. */
    private data class Known(val protocol: Int, val engineOnly: Boolean)
    private var known: Known? = null

    // Rolling stats for status and obd_stats records.
    private var statWindowStart = 0L
    private var statRequests = 0
    private var statLatencyNs = 0L
    private val pidCounts = HashMap<Int, Long>()

    fun start() {
        running = true
        thread = Thread(::run, "fuelish-obd").also { it.start() }
    }

    fun stop() {
        running = false
        runCatching { transport?.close() } // unblocks a pending read/connect
        thread?.join(5_000)
        status = status.copy(state = "off")
    }

    private fun setState(state: String, detail: String = "") {
        status = status.copy(state = state, detail = detail)
    }

    private fun event(ev: String, detail: String = "") {
        val now = nanoTime()
        sink.emit("obd_event", now, JsonLine("obd_event").n("rx", now).s("ev", ev).s("detail", detail).build())
    }

    private fun run() {
        var backoffMs = 2_000L
        var attempts = 0
        while (running) {
            // A link lost mid-drive is retried at once: the car is still running, and every second
            // waiting is a second of the drive without engine data. Failing to connect backs off.
            var wait = backoffMs
            try {
                setState("connecting")
                attempts++
                val t = connect()
                transport = t
                event("connected", t.connectInfo)
                backoffMs = 2_000L
                t.use { runConnected(it) }
            } catch (e: Exception) {
                if (!running) break
                if (e is ObdStalled) onStall()
                if (status.state == "polling") wait = 500L
                event("disconnected", e.toString())
                setState("disconnected", "${e.message ?: e} — retrying in ${"%.1f".format(wait / 1000.0)}s")
                summary.put("connectAttempts", attempts)
            } finally {
                transport = null
            }
            if (!running) break
            sleep(wait)
            if (wait == backoffMs) backoffMs = minOf(backoffMs * 2, 30_000L)
        }
    }

    private fun onStall() {
        stalls++
        summary.put("stalls", stalls)
        if (cfg.optInt("maxPidsPerRequest", 0) > 0) return // set by hand: leave it
        val asked = benchAsked.takeIf { it > 0 } ?: maxBatch
        benchAsked = 0
        val before = limit.cap
        val cap = limit.afterStall(asked)
        onLimitChanged(limit)
        if (cap == before) return
        if (maxBatch > cap) maxBatch = cap
        status = status.copy(maxBatch = maxBatch)
        event("batch_lowered", "stalled asking for $asked PIDs at once; at most $cap per request from now on")
    }

    /** Runs until [running] goes false or the link fails (throws). Visible for tests. */
    fun runConnected(t: ObdTransport) {
        val session = ElmSession(t, nanoTime) { r -> recordRaw(r) }
        val resume = known
        initAdapter(session, resume?.protocol)
        if (resume != null && running) {
            if (resumeVehicle(session, resume)) poll(session)
            else {
                // Not the car it was (or not answering yet): start over, searching for the protocol.
                known = null
                session.cmd("ATSP" + cfg.optString("protocol", "0").uppercase())
            }
        }
        while (running) {
            if (!discoverVehicle(session)) {
                setState("waiting_vehicle", "no response from car (ignition off?)")
                sleep(5_000)
                continue
            }
            if (cfg.optBoolean("benchmark", true) && !reuseBenchmark(session)) {
                benchmark(session)
                if (cfg.optInt("maxPidsPerRequest", 0) == 0) {
                    profile = ObdProfile(protocol, mainEcu, supported.toSet(), engineOnly, maxBatch).also(onProfile)
                }
            }
            known = Known(protocol, engineOnly)
            poll(session)
        }
    }

    /**
     * After a reconnect in the same recording: sets the addressing the benchmark chose and checks
     * the car answers on the protocol already found. False sends it back to full discovery.
     */
    private fun resumeVehicle(s: ElmSession, k: Known): Boolean {
        setState("discovering", "reconnected; resuming")
        if (k.engineOnly) {
            if (!engineOnlyAddress(s)) return false
        } else allEcus(s)
        engineOnly = k.engineOnly
        val r = s.cmd("0100", 5_000)
        if (r.status == ElmStatus.TIMEOUT) throw ObdDisconnected("adapter stopped answering")
        if (r.status != ElmStatus.OK || ObdParser.parse(r.lines, protocol).isEmpty()) return false
        event("resumed", "protocol ${Integer.toHexString(k.protocol).uppercase()}, ${maxBatch} PIDs per request, ${if (engineOnly) "engine ECU only" else "all ECUs"}")
        return true
    }

    private fun recordRaw(r: ElmResponse) {
        sink.emit(
            "obd_raw", r.doneNs,
            JsonLine("obd_raw").n("tx", r.sentNs).n("rx", r.doneNs).s("cmd", r.cmd).s("st", r.status.name).s("resp", r.raw).build(),
        )
    }

    /**
     * [protocol]: the one this recording already found (ATSP n instead of the configured search).
     * Otherwise, with the configured search left on auto, the one this adapter's car used last time is
     * tried first (ATSP A n), skipping the ~5 s search.
     */
    private fun initAdapter(s: ElmSession, protocol: Int? = null) {
        setState("initializing")
        val z = s.cmd("ATZ", 5_000)
        if (z.status == ElmStatus.TIMEOUT) throw ObdDisconnected("adapter did not answer ATZ")
        sleep(500)
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH1", "ATAT1")) s.cmd(c)
        s.cmd("ATSP" + (protocol?.let { Integer.toHexString(it).uppercase() } ?: searchProtocol()))
        val info = JSONObject()
        for (c in listOf("ATI", "AT@1", "STI", "STDI", "ATRV")) {
            val r = s.cmd(c)
            if (r.status == ElmStatus.OK) info.put(c, r.lines.joinToString(" / "))
        }
        summary.put("adapter", info)
        val adapterName = info.optString("STDI").ifEmpty { info.optString("ATI") }
        status = status.copy(adapter = adapterName, adapterVolts = info.optString("ATRV"))
        event("adapter_ready", info.toString())
    }

    private fun searchProtocol(): String {
        val configured = cfg.optString("protocol", "0").uppercase()
        val last = profile?.protocol ?: return configured
        return if (configured == "0") "A" + Integer.toHexString(last).uppercase() else configured
    }

    /** Returns false if the car does not answer (ignition off, wrong protocol, ...). */
    private fun discoverVehicle(s: ElmSession): Boolean {
        // Discovery always asks every ECU, so it can see them all.
        if (engineOnly) {
            allEcus(s)
            engineOnly = false
        }
        setState("discovering", "searching for protocol")
        val first = s.cmd("0100", 15_000)
        if (first.status == ElmStatus.TIMEOUT) throw ObdDisconnected("adapter stopped answering")
        if (first.status != ElmStatus.OK) return false

        val dpn = s.cmd("ATDPN").lines.firstOrNull().orEmpty().removePrefix("A")
        protocol = dpn.toIntOrNull(16) ?: 0
        val dp = s.cmd("ATDP").lines.firstOrNull().orEmpty()
        status = status.copy(protocol = dp)

        val perEcu = JSONObject()
        val all = sortedSetOf<Int>()
        var resp = first
        var base = 0x00
        while (true) {
            for (m in ObdParser.parse(resp.lines, protocol)) {
                val v = Mode01.split(m.payload, listOf(base)).firstOrNull { it.pid == base } ?: continue
                val pids = Pids.decodeBitmap(base, v.data)
                val arr = perEcu.optJSONArray(m.ecu) ?: JSONArray().also { perEcu.put(m.ecu, it) }
                pids.forEach { arr.put(Pids.hex(it)) }
                all += pids
            }
            val nextBase = base + 0x20
            if (nextBase > 0xE0 || nextBase !in all) break
            base = nextBase
            resp = s.cmd("01" + Pids.hex(base))
            if (resp.status != ElmStatus.OK) break
        }
        supported = all.filterTo(sortedSetOf()) { !Pids.isBitmapPid(it) }
        ecuPids = perEcu.keys().asSequence().associateWith { e ->
            val a = perEcu.getJSONArray(e)
            (0 until a.length()).map { a.getString(it).toInt(16) }.toSet()
        }
        if (supported.isEmpty()) return false

        // ECU #1 (7E8 / 18DAF110) is the engine by OBD convention; otherwise the one supporting the most.
        val ecus = perEcu.keys().asSequence().toList()
        mainEcu = ecus.firstOrNull { it == "7E8" || it == "18DAF110" }
            ?: ecus.maxByOrNull { perEcu.getJSONArray(it).length() } ?: ""
        val discovery = JSONObject()
            .put("protocolNumber", dpn).put("protocol", dp).put("mainEcu", mainEcu)
            .put("supportedByEcu", perEcu)
            .put("supported", JSONArray(supported.map { Pids.hex(it) }))
            .put("unknownToDecoder", JSONArray(supported.filter { it !in Pids.all }.map { Pids.hex(it) }))
            .put("pidDefinitions", JSONObject().apply {
                supported.mapNotNull { Pids.all[it] }.forEach { d ->
                    put(Pids.hex(d.pid), JSONObject().put("name", d.name).put("bytes", d.bytes).put("fields", JSONArray(d.fields.map {
                        JSONObject().put("name", it.name).put("unit", it.unit).put("formula", it.formula)
                    })))
                }
            })

        if (cfg.optBoolean("readVehicleInfo", true)) discovery.put("vehicleInfo", readVehicleInfo(s))
        if (cfg.optBoolean("readDtcs", true)) {
            val dtc = JSONObject()
            for (c in listOf("03", "07", "0A")) {
                val r = s.cmd(c, 5_000)
                dtc.put(c, JSONObject().put("status", r.status.name).put("lines", JSONArray(r.lines)))
            }
            discovery.put("dtcRaw", dtc)
        }
        summary.put("connected", true)
        summary.put("protocol", dp)
        summary.put("discovery", discovery)
        val now = nanoTime()
        sink.emit("obd_discovery", now, JsonLine("obd_discovery").n("rx", now).raw("d", discovery.toString()).build())
        status = status.copy(supportedPids = supported.size)
        return true
    }

    private fun readVehicleInfo(s: ElmSession): JSONObject {
        val out = JSONObject()
        val r = s.cmd("0900")
        if (r.status != ElmStatus.OK) return out.put("supported", JSONArray())
        val sup = ObdParser.parse(r.lines, protocol).flatMap { m ->
            val p = m.payload.map { it.toInt() and 0xFF }
            if (p.size >= 6 && p[0] == 0x49 && p[1] == 0x00) Pids.decodeBitmap(0, p.subList(2, 6).toIntArray()) else emptyList()
        }.toSortedSet()
        out.put("supported", JSONArray(sup.map { Pids.hex(it) }))
        for (pid in listOf(0x02, 0x04, 0x06, 0x0A).filter { it in sup }) {
            val rr = s.cmd("09" + Pids.hex(pid), 5_000)
            val msgs = ObdParser.parse(rr.lines, protocol)
            out.put(Pids.hex(pid), JSONArray(msgs.map { m ->
                JSONObject().put("ecu", m.ecu).put("hex", ObdParser.toHex(m.payload))
                    .put("ascii", m.payload.drop(3).map { it.toInt().toChar() }.filter { it in ' '..'~' }.joinToString("").trim())
            }))
            if (pid == 0x02) {
                val vin = msgs.firstOrNull()?.payload?.drop(3)?.map { it.toInt().toChar() }?.filter { it.isLetterOrDigit() }?.joinToString("").orEmpty()
                if (vin.isNotEmpty()) {
                    out.put("vin", vin)
                    status = status.copy(vin = vin)
                }
            }
        }
        return out
    }

    /** Measures single-PID latency and finds the largest multi-PID request the ECU answers fully. */
    // ---------- addressing ----------
    // Requests normally go to every ECU (functional address 7DF / 18DB33F1), and on the Civic the
    // transmission ECU then answers half of them with copies of the engine's values. Addressing the
    // engine ECU alone (physical: 7E0 / 18DA10F1) skips those. Used only when the engine ECU supports
    // every PID any ECU does, so nothing is lost, and only if the benchmark finds it faster.

    private fun canAddressEngineOnly(): Boolean {
        val mine = ecuPids[mainEcu] ?: return false
        return (mainEcu.length == 3 || (mainEcu.length == 8 && mainEcu.startsWith("18DAF1"))) && supported.all { it in mine }
    }

    private fun engineOnlyAddress(s: ElmSession): Boolean = when (mainEcu.length) {
        3 -> s.cmd("ATSH%03X".format(mainEcu.toInt(16) - 8)).status == ElmStatus.OK
        8 -> s.cmd("ATCP18").status == ElmStatus.OK && s.cmd("ATSHDA${mainEcu.substring(6)}F1").status == ElmStatus.OK
        else -> false
    }

    private fun allEcus(s: ElmSession) {
        if (mainEcu.length == 8) {
            s.cmd("ATCP18")
            s.cmd("ATSHDB33F1")
        } else s.cmd("ATSH7DF")
    }

    /**
     * Uses the last benchmark of this adapter's car instead of running one (see [ObdProfile]), when
     * discovery found the same car and it hasn't been reused [ObdProfile.REBENCH_AFTER] times.
     * Records an `obd_bench` saying so. False: benchmark as usual.
     */
    private fun reuseBenchmark(s: ElmSession): Boolean {
        val p = profile ?: return false
        if (cfg.optInt("maxPidsPerRequest", 0) > 0 || p.uses >= ObdProfile.REBENCH_AFTER) return false
        if (!p.sameCar(protocol, mainEcu, supported)) return false
        val mode = cfg.optString("engineOnly", "auto")
        val engine = p.engineOnly && mode != "off" && canAddressEngineOnly()
        if (engine) {
            if (!engineOnlyAddress(s)) {
                allEcus(s)
                return false
            }
        }
        engineOnly = engine
        maxBatch = if (limit.cap > 0) minOf(p.batch, limit.cap) else p.batch
        profile = p.copy(uses = p.uses + 1).also(onProfile)
        val bench = JSONObject().put("remembered", true).put("uses", p.uses + 1)
            .put("addressing", if (engine) "engine_only" else "all_ecus").put("chosenBatch", maxBatch)
        if (limit.cap > 0) bench.put("stallLimit", limit.cap)
        summary.put("benchmark", bench)
        val now = nanoTime()
        sink.emit("obd_bench", now, JsonLine("obd_bench").n("rx", now).raw("b", bench.toString()).build())
        status = status.copy(maxBatch = maxBatch)
        return true
    }

    private fun benchmark(s: ElmSession) {
        setState("benchmarking")
        val bench = JSONObject()
        val fastCfg = Config.hexList(cfg.optJSONArray("fast"))
        val candidates = (fastCfg.filter { it in supported } + supported.filter { it !in fastCfg })
            .filter { Pids.all.containsKey(it) }.take(if (limit.cap > 0) minOf(limit.cap, BatchLimit.MAX) else BatchLimit.MAX)
        if (candidates.isEmpty()) {
            maxBatch = 1
            return
        }
        fun trial(pids: List<Int>, reps: Int): Pair<Boolean, List<Long>> {
            val lat = mutableListOf<Long>()
            var allOk = true
            repeat(reps) {
                val r = s.cmd("01" + pids.joinToString("") { Pids.hex(it) }, cfg.optLong("requestTimeoutMs", 2_000))
                if (r.status == ElmStatus.TIMEOUT) {
                    benchAsked = pids.size
                    throw ObdStalled("timeout during benchmark")
                }
                val got = ObdParser.parse(r.lines, protocol).flatMap { Mode01.split(it.payload, pids) }.map { it.pid }.toSet()
                if (!got.containsAll(pids)) allOk = false
                lat += r.latencyNs
            }
            return allOk to lat
        }
        fun stats(l: List<Long>) = JSONObject().put("n", l.size).put("meanMs", l.average() / 1e6)
            .put("minMs", (l.minOrNull() ?: 0) / 1e6).put("maxMs", (l.maxOrNull() ?: 0) / 1e6)

        /** Largest batch answered completely, and PIDs per second at that batch; details into [out]. */
        fun measure(out: JSONObject): Pair<Int, Double> {
            val (singleOk, single) = trial(candidates.take(1), 10)
            out.put("single", stats(single).put("pid", Pids.hex(candidates[0])).put("complete", singleOk))
            var best = if (singleOk) 1 else 0
            var rate = if (singleOk) 1 / (single.average() / 1e9) else 0.0
            val multi = JSONObject()
            for (k in 2..candidates.size) {
                val (ok, lat) = trial(candidates.take(k), 4)
                val pps = k / (lat.average() / 1e9)
                multi.put(k.toString(), stats(lat).put("complete", ok).put("pidsPerSec", pps))
                if (!ok) break
                best = k
                rate = pps
            }
            out.put("multi", multi).put("maxCompleteBatch", best)
            return best to rate
        }

        val (bestAll, rateAll) = measure(bench)
        val mode = cfg.optString("engineOnly", "auto") // auto | on | off
        var useEngine = false
        var best = bestAll
        if (mode != "off" && canAddressEngineOnly() && engineOnlyAddress(s)) {
            val e = JSONObject()
            val (bestEng, rateEng) = measure(e)
            bench.put("engineOnly", e.put("ecu", mainEcu).put("pidsPerSec", rateEng))
            bench.put("allEcusPidsPerSec", rateAll)
            // Engine-only must answer at least as many PIDs per request completely, and be 5% faster.
            useEngine = bestEng > 0 && (mode == "on" || (bestEng >= bestAll && rateEng >= rateAll * 1.05))
            if (useEngine) best = bestEng else allEcus(s)
        } else if (mode != "off") {
            bench.put("engineOnly", JSONObject().put("skipped", if (canAddressEngineOnly()) "adapter refused the header" else "another ECU supports PIDs the engine ECU doesn't"))
            allEcus(s)
        }
        engineOnly = useEngine
        bench.put("addressing", if (useEngine) "engine_only" else "all_ecus")
        val forced = cfg.optInt("maxPidsPerRequest", 0)
        maxBatch = if (forced > 0) forced else maxOf(1, best)
        bench.put("chosenBatch", maxBatch)
        if (limit.cap > 0) bench.put("stallLimit", limit.cap)
        summary.put("benchmark", bench)
        val now = nanoTime()
        sink.emit("obd_bench", now, JsonLine("obd_bench").n("rx", now).raw("b", bench.toString()).build())
        status = status.copy(maxBatch = maxBatch)
    }

    private fun buildItems(): List<PollItem> {
        val fast = Config.hexList(cfg.optJSONArray("fast")).toSet()
        val medium = Config.hexList(cfg.optJSONArray("medium")).toSet()
        val slow = Config.hexList(cfg.optJSONArray("slow")).toSet()
        fun ms(k: String, d: Long) = cfg.optLong(k, d) * 1_000_000
        return supported.map { pid ->
            val (tier, interval) = when (pid) {
                in fast -> PollScheduler.FAST to ms("fastIntervalMs", 0)
                in medium -> "medium" to ms("mediumIntervalMs", 500)
                in slow -> "slow" to ms("slowIntervalMs", 5_000)
                else -> "other" to ms("otherIntervalMs", 10_000)
            }
            PollItem(pid, interval, tier, Pids.all.containsKey(pid))
        }
    }

    private fun poll(s: ElmSession) {
        setState("polling")
        polled = true
        // Airflow and the commanded air-fuel ratio in every request (see PollScheduler), unless the
        // config names others ("everyRequest": [] turns it off).
        val pinned = cfg.optJSONArray("everyRequest")?.let { Config.hexList(it).toSet() } ?: setOf(0x10, 0x44)
        val sched = PollScheduler(buildItems(), maxBatch, pinned)
        val timeoutMs = cfg.optLong("requestTimeoutMs", 2_000)
        val rvIntervalNs = cfg.optLong("adapterVoltageIntervalMs", 5_000) * 1_000_000
        val demoteAfter = cfg.optInt("demoteAfterMisses", 5)
        val demotedNs = cfg.optLong("demotedIntervalMs", 30_000) * 1_000_000
        // The Civic answers NO DATA to everything once the ignition is off (no ERROR), so a run of
        // requests with nothing answered at all is how switching off shows up.
        val lostAfterSilent = cfg.optInt("vehicleLostAfterSilent", 5)
        // A stalled link never came back on the same connection in recorded drives: reconnect soon.
        // The voltage check counts too, so it can't add another wait between them.
        val maxTimeouts = cfg.optInt("timeoutsBeforeReconnect", 2)
        var silent = 0
        var lastRv = nanoTime()
        var timeouts = 0
        var errors = 0
        statWindowStart = nanoTime()
        val values = HashMap<String, String>()
        val numbers = HashMap<String, Double>()
        var lastUi = 0L

        while (running) {
            val now = nanoTime()
            if (rvIntervalNs > 0 && now - lastRv >= rvIntervalNs) {
                lastRv = now
                val rv = s.cmd("ATRV")
                if (rv.status == ElmStatus.TIMEOUT && ++timeouts >= maxTimeouts) throw ObdStalled("$timeouts consecutive timeouts")
                rv.lines.firstOrNull()?.let { v ->
                    status = status.copy(adapterVolts = v)
                    sink.emit("obd:adapter_v", rv.doneNs, JsonLine("obd_adapter").n("rx", rv.doneNs).s("rv", v).build())
                }
            }
            val batch = sched.next(now)
            if (batch.isEmpty()) {
                sleep(((sched.nextDueNs() - now) / 1_000_000).coerceIn(1, 50))
                continue
            }
            val pids = batch.map { it.pid }
            val r = s.cmd("01" + pids.joinToString("") { Pids.hex(it) }, timeoutMs)
            when (r.status) {
                ElmStatus.TIMEOUT -> if (++timeouts >= maxTimeouts) throw ObdStalled("$timeouts consecutive timeouts")
                ElmStatus.ERROR -> if (++errors >= 5) {
                    event("vehicle_lost", r.lines.joinToString(" / "))
                    return // back to discovery; car probably switched off
                }
                else -> {
                    timeouts = 0
                    errors = 0
                }
            }
            val answered = HashSet<Int>()
            for (m in ObdParser.parse(r.lines, protocol)) {
                for (v in Mode01.split(m.payload, pids)) {
                    if (v.pid !in pids) continue
                    answered += v.pid
                    emitValue(r, m.ecu, v, values, numbers)
                }
            }
            if (answered.isEmpty() && r.status != ElmStatus.TIMEOUT) {
                if (lostAfterSilent > 0 && ++silent >= lostAfterSilent) {
                    event("vehicle_lost", "$silent requests in a row with nothing answered (last: ${r.lines.joinToString(" / ")})")
                    return // back to discovery, which waits for the car to answer again
                }
            } else if (answered.isNotEmpty()) silent = 0
            for (it in sched.completed(batch, answered, r.doneNs)) {
                event("pid_restored", "${Pids.hex(it.pid)} answered again; back to every ${it.intervalNs / 1_000_000}ms")
            }
            for (it in batch) {
                if (it.consecutiveMisses == demoteAfter && it.intervalNs < demotedNs) {
                    it.intervalNs = demotedNs
                    event("pid_demoted", "${Pids.hex(it.pid)} unanswered $demoteAfter times; polling every ${demotedNs / 1_000_000_000}s")
                }
            }
            statRequests++
            statLatencyNs += r.latencyNs
            if (r.doneNs - lastUi >= 1_000_000_000L) {
                lastUi = r.doneNs
                status = status.copy(values = HashMap(values), numbers = HashMap(numbers))
            }
            if (r.doneNs - statWindowStart >= 10_000_000_000L) flushStats(sched, r.doneNs, values)
        }
    }

    private fun emitValue(r: ElmResponse, ecu: String, v: PidValue, values: HashMap<String, String>, numbers: HashMap<String, Double>) {
        pidCounts.merge(v.pid, 1L, Long::plus)
        val dataHex = v.data.joinToString("") { "%02X".format(it) }
        val def = v.def
        if (def == null) {
            sink.emit(
                "obd:pid" + Pids.hex(v.pid), r.doneNs,
                JsonLine("obd").n("tx", r.sentNs).n("rx", r.doneNs).s("ecu", ecu).s("pid", Pids.hex(v.pid)).s("data", dataHex).build(),
            )
            return
        }
        for (f in def.fields) {
            val value = runCatching { f.decode(v.data) }.getOrDefault(Double.NaN)
            val summary = if (ecu == mainEcu && f.name in SUMMARY_FIELDS && value.isFinite()) doubleArrayOf(value) else null
            sink.emit(
                "obd:" + f.name, r.doneNs,
                JsonLine("obd").n("tx", r.sentNs).n("rx", r.doneNs).s("ecu", ecu).s("pid", Pids.hex(v.pid)).s("data", dataHex)
                    .s("f", f.name).d("val", value).s("u", f.unit).build(),
                summary,
            )
            values[f.name] = if (value.isFinite()) "%.4g %s".format(value, f.unit) else "–"
            if (ecu == mainEcu && value.isFinite()) numbers[f.name] = value
        }
    }

    private fun flushStats(sched: PollScheduler, now: Long, values: Map<String, String>) {
        val secs = (now - statWindowStart) / 1e9
        val rps = statRequests / secs
        val lat = if (statRequests > 0) statLatencyNs / statRequests / 1e6 else 0.0
        val perPid = JSONObject()
        for (it in sched.items) {
            perPid.put(Pids.hex(it.pid), JSONObject().put("polls", it.polls).put("answered", it.answered)
                .put("tier", it.tier).put("intervalMs", it.intervalNs / 1_000_000))
        }
        sink.emit(
            "obd_stats", now,
            JsonLine("obd_stats").n("rx", now).d("windowS", secs).n("requests", statRequests.toLong())
                .d("reqPerSec", rps).d("meanLatencyMs", lat).n("batch", sched.maxBatch).raw("pids", perPid.toString()).build(),
        )
        summary.put("lastStats", JSONObject().put("reqPerSec", rps).put("meanLatencyMs", lat).put("pids", perPid))
        status = status.copy(requestsPerSec = rps, meanLatencyMs = lat, values = HashMap(values))
        statWindowStart = now
        statRequests = 0
        statLatencyNs = 0
    }

    companion object {
        /** Engine values summarized per second in each chunk's stats (see EngineSummary). */
        val SUMMARY_FIELDS = setOf(
            "rpm", "speed", "throttle", "rel_throttle", "accel_pedal_d", "engine_load", "abs_load", "maf", "map",
            "commanded_lambda", "fuel_rate", "fuel_sys1", "stft_b1", "ltft_b1", "timing_advance", "coolant_temp", "iat",
            "fuel_level", "module_voltage", "dtc_count", "mil_on",
        )
    }
}

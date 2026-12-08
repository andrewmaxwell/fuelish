package app.fuelish.obd

import app.fuelish.Config
import app.fuelish.record.RecordSink
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

class ObdTest {
    @Test
    fun parsesSingleAndMultiFrameCan() {
        val msgs = ObdParser.parse(
            listOf("7E804410C1AF8", "7E81013490201324847", "7E8214643324635584748", "7E82230303030303000"),
            6,
        )
        assertEquals(2, msgs.size)
        assertEquals("410C1AF8", ObdParser.toHex(msgs[0].payload))
        assertEquals("7E8", msgs[1].ecu)
        assertEquals(19, msgs[1].payload.size)
    }

    @Test
    fun splitsMultiPidResponseAndDecodes() {
        val payload = ObdParser.hexToBytes("410C1AF80D3210019011FF")!!
        val vals = Mode01.split(payload, listOf(0x0C, 0x0D, 0x10, 0x11))
        assertEquals(listOf(0x0C, 0x0D, 0x10, 0x11), vals.map { it.pid })
        assertEquals(1726.0, vals[0].def!!.fields[0].decode(vals[0].data), 1e-9)
        assertEquals(50.0, vals[1].def!!.fields[0].decode(vals[1].data), 1e-9)
        assertEquals(4.0, vals[2].def!!.fields[0].decode(vals[2].data), 1e-9)
        assertEquals(100.0, vals[3].def!!.fields[0].decode(vals[3].data), 1e-9)
    }

    @Test
    fun bitmapDecoding() {
        // 0100 -> BE 1F A8 13 is the classic example: 01,03-07,0C-10,11,13,15,1C,1F,20
        val pids = Pids.decodeBitmap(0, intArrayOf(0xBE, 0x1F, 0xA8, 0x13))
        assertEquals(listOf(1, 3, 4, 5, 6, 7, 0x0C, 0x0D, 0x0E, 0x0F, 0x10, 0x11, 0x13, 0x15, 0x1C, 0x1F, 0x20), pids)
    }

    @Test
    fun allowlistRejectsWritesAndClears() {
        for (bad in listOf("04", "0400", "08", "2E1234", "3101", "ATMA", "ATPP", "10 03", "STPX", "ATBRD")) {
            assertThrows(bad, IllegalArgumentException::class.java) { ElmAllowlist.check(bad) }
        }
        for (ok in listOf("ATZ", "ATSP0", "ATSPA7", "0100", "010C0D11", "0902", "03", "STDI", "ATRV")) ElmAllowlist.check(ok)
    }

    @Test
    fun schedulerKeepsFastSignalsDominantButServesSlowOnes() {
        val fast = listOf(0x0C, 0x0D, 0x11).map { PollItem(it, 0, PollScheduler.FAST, true) }
        val slow = (0x40 until 0x50).map { PollItem(it, 5_000_000_000L, "slow", true) }
        val s = PollScheduler(fast + slow, 1)
        var t = 0L
        while (t < 60_000_000_000L) { // 60 s at 50 ms per request
            val b = s.next(t)
            t += 50_000_000
            s.completed(b, b.map { it.pid }.toSet(), t)
        }
        val fastPolls = fast.sumOf { it.polls }
        val slowPolls = slow.sumOf { it.polls }
        assertTrue("each slow pid ~every 5 s, got ${slow.map { it.polls }}", slow.all { it.polls in 9..13 })
        assertTrue("fast share ${fastPolls}/${fastPolls + slowPolls}", fastPolls > slowPolls * 3)
    }

    @Test
    fun schedulerSharesBatchesEvenlyAmongFastPids() {
        // The Civic's setup: 8 fast PIDs, 14 medium every 500 ms, 6 PIDs per request.
        val fast = listOf(0x04, 0x0B, 0x0C, 0x0D, 0x10, 0x11, 0x44, 0x49).map { PollItem(it, 0, PollScheduler.FAST, true) }
        val medium = (0x60 until 0x6E).map { PollItem(it, 500_000_000L, "medium", true) }
        val s = PollScheduler(fast + medium, 6)
        var t = 0L
        while (t < 60_000_000_000L) {
            val b = s.next(t)
            t += 60_000_000
            s.completed(b, b.map { it.pid }.toSet(), t)
        }
        val polls = fast.map { it.polls }
        assertTrue("fast polls should be even, got $polls", polls.max() <= polls.min() * 1.1)
    }

    @Test
    fun fuelReadingsRideInEveryRequestEvenWhenTheLinkStalls() {
        // The Civic's setup, with requests taking 700 ms (a Bluetooth stall): the 14 medium PIDs are
        // overdue every turn. Without pinning, airflow (0x10) would be crowded out for whole seconds.
        fun run(pinned: Set<Int>): List<PollItem> {
            val fast = listOf(0x04, 0x0B, 0x0C, 0x0D, 0x10, 0x11, 0x44, 0x49).map { PollItem(it, 0, PollScheduler.FAST, true) }
            val medium = (0x60 until 0x6E).map { PollItem(it, 500_000_000L, "medium", true) }
            val s = PollScheduler(fast + medium, 6, pinned)
            var t = 0L
            val batches = mutableListOf<List<PollItem>>()
            while (t < 20_000_000_000L) {
                val b = s.next(t)
                batches += b
                t += 700_000_000
                s.completed(b, b.map { it.pid }.toSet(), t)
            }
            return batches.map { b -> b.firstOrNull { it.pid == 0x10 } ?: PollItem(-1, 0, "none", true) }
        }
        val unpinned = run(emptySet()).count { it.pid == 0x10 }
        val pinnedRuns = run(setOf(0x10, 0x44))
        assertTrue("airflow in every request when pinned", pinnedRuns.all { it.pid == 0x10 })
        assertTrue("without pinning airflow was starved ($unpinned of ${pinnedRuns.size})", unpinned < pinnedRuns.size / 2)
    }

    @Test
    fun pinnedPidsLeaveRoomAndStepAsideWhenDemoted() {
        val maf = PollItem(0x10, 0, PollScheduler.FAST, true)
        val lambda = PollItem(0x44, 0, PollScheduler.FAST, true)
        val slow = PollItem(0x05, 5_000_000_000L, "slow", true)
        // Two per request: no room to pin both and still serve anything else, so nothing is pinned.
        assertEquals(2, PollScheduler(listOf(maf, lambda, slow), 2, setOf(0x10, 0x44)).next(0).size)
        val s = PollScheduler(listOf(maf, lambda, slow), 3, setOf(0x10, 0x44))
        assertEquals(setOf(0x10, 0x44, 0x05), s.next(0).map { it.pid }.toSet())
        // A demoted pinned PID (the car stopped answering it) isn't forced in: here the request
        // fills up with what's due instead. (With a slot spare it may still ride along, like any fast PID.)
        lambda.intervalNs = 30_000_000_000L
        lambda.lastNs = 0
        val slow2 = PollItem(0x06, 5_000_000_000L, "slow", true)
        val s2 = PollScheduler(listOf(maf, lambda, slow, slow2), 3, setOf(0x10, 0x44))
        assertEquals(setOf(0x10, 0x05, 0x06), s2.next(1).map { it.pid }.toSet())
    }

    @Test
    fun schedulerBatchesWhenAllowed() {
        val items = listOf(0x0C, 0x0D, 0x11, 0x04).map { PollItem(it, 0, PollScheduler.FAST, true) } +
            PollItem(0x05, 5_000_000_000L, "slow", true)
        val s = PollScheduler(items, 3)
        assertEquals(3, s.next(0).size)
    }

    @Test
    fun schedulerRestoresDemotedPidWhenAnsweredAgain() {
        val fast = PollItem(0x0C, 0, PollScheduler.FAST, true)
        val s = PollScheduler(listOf(fast), 1)
        fast.intervalNs = 30_000_000_000L // demoted
        assertEquals(listOf(fast), s.completed(listOf(fast), setOf(0x0C), 1))
        assertEquals(0L, fast.intervalNs)
        assertFalse(fast.demoted)
    }

    @Test
    fun schedulerDoesNotCountWholeCarSilenceAsMisses() {
        val items = listOf(0x0C, 0x0D, 0x11).map { PollItem(it, 0, PollScheduler.FAST, true) }
        val s = PollScheduler(items, 3)
        repeat(10) { s.completed(items, emptySet(), it.toLong()) }
        assertTrue(items.all { it.consecutiveMisses == 0 })
        // One PID unanswered while others answer is a real miss.
        s.completed(items, setOf(0x0C, 0x0D), 11)
        assertEquals(1, items.first { it.pid == 0x11 }.consecutiveMisses)
        // So is a single-PID request with no answer.
        s.completed(listOf(items[0]), emptySet(), 12)
        assertEquals(1, items[0].consecutiveMisses)
    }

    private class CollectSink : RecordSink {
        val lines: MutableList<Pair<String, String>> = Collections.synchronizedList(mutableListOf())
        val summarized: MutableList<Pair<String, Double>> = Collections.synchronizedList(mutableListOf())
        override fun emit(stream: String, tNs: Long, line: String, track: DoubleArray?) {
            lines += stream to line
            if (track != null) summarized += stream to track[0]
        }
        fun streams() = synchronized(lines) { lines.map { it.first } }
    }

    private fun runRecorder(
        fake: FakeElm, cfgOverride: String = "{}", profile: ObdProfile? = null, onProfile: (ObdProfile) -> Unit = {},
        until: (CollectSink) -> Boolean,
    ): Pair<ObdRecorder, CollectSink> {
        val cfg = Config.parse("""{"obd": $cfgOverride}""").obd
        val sink = CollectSink()
        val rec = ObdRecorder(cfg, { fake }, sink, System::nanoTime, sleep = { Thread.sleep(minOf(it, 20)) }, profile = profile, onProfile = onProfile)
        rec.start()
        val deadline = System.currentTimeMillis() + 10_000
        while (!until(sink) && System.currentTimeMillis() < deadline) Thread.sleep(10)
        rec.stop()
        return rec to sink
    }

    @Test
    fun endToEndAgainstFakeAdapter() {
        val fake = FakeElm()
        val (rec, sink) = runRecorder(fake) { s -> s.streams().count { it == "obd:rpm" } >= 50 }
        val streams = sink.streams()
        assertTrue(streams.count { it == "obd:rpm" } >= 50)
        assertTrue("obd_discovery" in streams)
        assertTrue("obd_bench" in streams)
        assertTrue(streams.count { it == "obd_raw" } > 50)
        val discovery = JSONObject(sink.lines.first { it.first == "obd_discovery" }.second).getJSONObject("d")
        assertEquals("2HGFC2F5XGH000000", discovery.getJSONObject("vehicleInfo").getString("vin"))
        assertEquals(6, rec.summary.getJSONObject("benchmark").getInt("maxCompleteBatch"))
        // Nothing outside the read-only allowlist was ever sent.
        fake.received.forEach { ElmAllowlist.check(it) }
        val rpm = JSONObject(sink.lines.first { it.first == "obd:rpm" }.second)
        assertEquals(1726.0, rpm.getDouble("val"), 1e-9)
        assertEquals("rpm", rpm.getString("u"))
        assertEquals("1AF8", rpm.getString("data"))
        assertEquals("7E8", rpm.getString("ecu"))
        // The engine ECU's values feed the engine summary; values outside the summary list don't.
        assertEquals("7E8", discovery.getString("mainEcu"))
        assertTrue(sink.summarized.any { it.first == "obd:rpm" && it.second == 1726.0 })
        assertTrue(sink.summarized.none { it.first == "obd:o2_present" })
    }

    @Test
    fun benchmarkFindsMultiPidLimit() {
        val (rec, _) = runRecorder(FakeElm(maxMultiPid = 3)) { it.streams().contains("obd_bench") }
        assertEquals(3, rec.summary.getJSONObject("benchmark").getInt("maxCompleteBatch"))
    }

    @Test
    fun waitsWhileIgnitionOffThenRecovers() {
        val fake = FakeElm(vehicleOn = false)
        Thread {
            Thread.sleep(300)
            fake.vehicleOn = true
        }.start()
        val (_, sink) = runRecorder(fake) { s -> s.streams().contains("obd:speed") }
        assertTrue(sink.streams().contains("obd:speed"))
        assertFalse(fake.received.isEmpty())
    }

    @Test
    fun noDataAfterIgnitionOffIsVehicleLostNotDemotion() {
        // Like the Civic: once switched off, every request gets NO DATA.
        val fake = FakeElm(offReply = "NO DATA")
        var switchedOff = false
        var restarted = false
        val (_, sink) = runRecorder(fake) { s ->
            val streams = s.streams()
            if (!switchedOff && streams.count { it == "obd:rpm" } >= 20) {
                fake.vehicleOn = false
                switchedOff = true
            }
            val events = synchronized(s.lines) { s.lines.filter { it.first == "obd_event" }.map { JSONObject(it.second).getString("ev") } }
            if (switchedOff && !restarted && "vehicle_lost" in events) {
                fake.vehicleOn = true
                restarted = true
            }
            restarted && streams.count { it == "obd_discovery" } >= 2 && streams.count { it == "obd:rpm" } >= 40
        }
        val events = sink.lines.filter { it.first == "obd_event" }.map { JSONObject(it.second).getString("ev") }
        assertTrue("events: $events", "vehicle_lost" in events)
        assertTrue("events: $events", "pid_demoted" !in events)
        assertEquals(2, sink.streams().count { it == "obd_discovery" })
        assertTrue(sink.streams().count { it == "obd:rpm" } >= 40)
    }

    @Test
    fun allowlistTakesRequestHeadersOnly() {
        for (c in listOf("ATSH7E0", "ATSH7DF", "ATCP18", "ATSHDA10F1", "ATSHDB33F1")) ElmAllowlist.check(c)
        for (c in listOf("ATSH7E", "ATSHDA10F1FF", "ATCPX1")) {
            assertTrue(c, runCatching { ElmAllowlist.check(c) }.isFailure)
        }
    }

    @Test
    fun engineOnlyAddressingAndBackToAllEcusAfterIgnitionOff() {
        val fake = FakeElm(offReply = "NO DATA")
        var switchedOff = false
        var restarted = false
        val (_, sink) = runRecorder(fake, """{"engineOnly": "on"}""") { s ->
            val streams = s.streams()
            if (!switchedOff && streams.count { it == "obd:rpm" } >= 20) {
                fake.vehicleOn = false
                switchedOff = true
            }
            val events = synchronized(s.lines) { s.lines.filter { it.first == "obd_event" }.map { JSONObject(it.second).getString("ev") } }
            if (switchedOff && !restarted && "vehicle_lost" in events) {
                fake.vehicleOn = true
                restarted = true
            }
            restarted && streams.count { it == "obd_bench" } >= 2 && streams.count { it == "obd:rpm" } >= 40
        }
        val bench = JSONObject(sink.lines.first { it.first == "obd_bench" }.second).getJSONObject("b")
        assertEquals("engine_only", bench.getString("addressing"))
        // Engine-only header set after the first benchmark, reset to all ECUs before rediscovering.
        val sent = fake.received
        val firstPhysical = sent.indexOf("ATSH7E0")
        assertTrue("sent: $sent", firstPhysical >= 0)
        val secondDiscovery = sent.withIndex().filter { it.value == "0100" }.map { it.index }.getOrNull(1) ?: -1
        assertTrue("second discovery after switch-off", secondDiscovery > firstPhysical)
        assertTrue("ATSH7DF before rediscovery", sent.subList(firstPhysical, secondDiscovery).contains("ATSH7DF"))
        assertTrue(sink.streams().count { it == "obd:rpm" } >= 40)
    }

    @Test
    fun benchmarkRecordsWhichAddressingItChose() {
        val (_, sink) = runRecorder(FakeElm()) { it.streams().contains("obd_bench") }
        val bench = JSONObject(sink.lines.first { it.first == "obd_bench" }.second).getJSONObject("b")
        assertTrue(bench.getString("addressing") in setOf("engine_only", "all_ecus"))
        assertTrue(bench.has("engineOnly"))
    }

    @Test
    fun reconnectsAfterLinkDrop() {
        var connects = 0
        var current = FakeElm()
        val cfg = Config.parse(null).obd
        val sink = CollectSink()
        val rec = ObdRecorder(cfg, {
            connects++
            current = FakeElm()
            current
        }, sink, System::nanoTime, sleep = { Thread.sleep(minOf(it, 20)) })
        rec.start()
        while (sink.streams().count { it == "obd:rpm" } < 10) Thread.sleep(10)
        current.dropLink = true
        val deadline = System.currentTimeMillis() + 10_000
        while (connects < 2 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        while ("resumed" !in events(sink) && System.currentTimeMillis() < deadline) Thread.sleep(10)
        rec.stop()
        assertTrue(connects >= 2)
        // The second connection resumes with what the first found: no second discovery.
        assertEquals(1, sink.streams().count { it == "obd_discovery" })
        assertTrue("resumed" in events(sink))
    }

    @Test
    fun connectTriesPreferredModeFirstAndTimesEachAttempt() {
        var now = 0L
        val tried = mutableListOf<String>()
        val (s, info) = BluetoothSppTransport.connectInOrder(BluetoothSppTransport.SECURE, { now }) { mode ->
            tried += mode
            if (mode == BluetoothSppTransport.SECURE) { now += 18_200_000_000; throw java.io.IOException("read failed, socket might closed") }
            now += 900_000_000
            "sock"
        }
        assertEquals("sock", s)
        assertEquals(listOf("secure", "insecure"), tried)
        assertEquals("insecure", info.mode)
        assertEquals("secure 18.2s failed (read failed, socket might closed); insecure 0.9s ok", info.log)

        val first = mutableListOf<String>()
        BluetoothSppTransport.connectInOrder(BluetoothSppTransport.INSECURE, { 0L }) { first += it; "ok" }
        assertEquals(listOf("insecure"), first)

        val e = assertThrows(java.io.IOException::class.java) {
            BluetoothSppTransport.connectInOrder<String>(BluetoothSppTransport.SECURE, { 0L }) { throw java.io.IOException("no") }
        }
        assertEquals("secure 0.0s failed (no); insecure 0.0s failed (no)", e.message)
    }

    private fun events(s: CollectSink) = synchronized(s.lines) { s.lines.filter { it.first == "obd_event" }.map { JSONObject(it.second).getString("ev") } }

    @Test
    fun stalledLinkReconnectsAfterTwoTimeoutsAndResumes() {
        val fakes = mutableListOf<FakeElm>()
        val cfg = Config.parse("""{"obd": {"requestTimeoutMs": 150}}""").obd
        val sink = CollectSink()
        val sleeps = Collections.synchronizedList(mutableListOf<Long>())
        val rec = ObdRecorder(cfg, { FakeElm().also { synchronized(fakes) { fakes += it } } }, sink, System::nanoTime, sleep = {
            sleeps += it
            Thread.sleep(minOf(it, 20))
        })
        rec.start()
        val deadline = System.currentTimeMillis() + 10_000
        while (sink.streams().count { it == "obd:rpm" } < 10 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        val first = synchronized(fakes) { fakes[0] }
        val rpmBefore = sink.streams().count { it == "obd:rpm" }
        first.stall = true
        while (sink.streams().count { it == "obd:rpm" } < rpmBefore + 10 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        rec.stop()

        val evs = sink.lines.filter { it.first == "obd_event" }.map { JSONObject(it.second) }
        val disc = evs.first { it.getString("ev") == "disconnected" }
        assertTrue(disc.getString("detail"), disc.getString("detail").contains("2 consecutive timeouts"))
        assertTrue("resumed" in evs.map { it.getString("ev") })
        // Retried at once (no 2 s backoff), and polled again without searching or benchmarking.
        assertTrue("sleeps: $sleeps", 500L in sleeps && 2_000L !in sleeps)
        assertTrue(sink.streams().count { it == "obd:rpm" } >= rpmBefore + 10)
        assertEquals(1, sink.streams().count { it == "obd_discovery" })
        assertEquals(1, sink.streams().count { it == "obd_bench" })
        val second = synchronized(fakes) { fakes[1] }.received
        assertTrue("sent: $second", "ATSP6" in second && "ATSP0" !in second)
        assertTrue("sent: $second", second.none { it == "0900" || it == "03" })
        second.forEach { ElmAllowlist.check(it) }
    }

    @Test
    fun batchLimitStepsDownOnStallsAndBackUpAfterCleanDrives() {
        val l = BatchLimit()
        assertEquals(5, l.afterStall(6))
        assertEquals(4, l.afterStall(6)) // still asking 6 this drive: the cap goes on down from 5
        l.afterStall(4); l.afterStall(3)
        assertEquals(BatchLimit.MIN, l.cap)
        l.afterDrive(polled = true, stalls = 1)
        l.afterDrive(polled = false, stalls = 0)
        assertEquals(0, l.cleanDrives)
        repeat(BatchLimit.RAISE_AFTER) { l.afterDrive(polled = true, stalls = 0) }
        assertEquals(4, l.cap)
        repeat(2 * BatchLimit.RAISE_AFTER) { l.afterDrive(polled = true, stalls = 0) }
        assertEquals(0, l.cap) // back to the benchmark's own choice
        // Small requests never set a limit.
        assertEquals(0, BatchLimit().afterStall(2))
    }

    @Test
    fun aStallAsksForFewerPidsPerRequestAfterward() {
        val fakes = mutableListOf<FakeElm>()
        val cfg = Config.parse("""{"obd": {"requestTimeoutMs": 150}}""").obd
        val sink = CollectSink()
        val saved = mutableListOf<Int>()
        val rec = ObdRecorder(cfg, { FakeElm().also { synchronized(fakes) { fakes += it } } }, sink, System::nanoTime,
            sleep = { Thread.sleep(minOf(it, 20)) }, onLimitChanged = { saved += it.cap })
        rec.start()
        val deadline = System.currentTimeMillis() + 10_000
        while (sink.streams().count { it == "obd:rpm" } < 10 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        val asked = rec.status.maxBatch
        synchronized(fakes) { fakes[0] }.stall = true
        while (synchronized(fakes) { fakes.size } < 2 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        val second = synchronized(fakes) { fakes[1] }
        while (runCatching { second.received.toList() }.getOrDefault(emptyList()).count { it.startsWith("01") && it.length > 4 } < 20 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        rec.stop()

        assertEquals(6, asked)
        assertEquals(1, rec.stalls)
        assertEquals(listOf(5), saved)
        assertTrue("batch_lowered" in events(sink))
        val polls = second.received.filter { it.startsWith("01") && it != "0100" }
        assertTrue("sent: $polls", polls.isNotEmpty() && polls.all { (it.length - 2) / 2 <= 5 })
    }

    @Test
    fun benchmarkTriesNoMoreThanTheLearnedLimit() {
        val elm = FakeElm()
        val cfg = Config.parse(null).obd
        val sink = CollectSink()
        val rec = ObdRecorder(cfg, { elm }, sink, System::nanoTime, sleep = { Thread.sleep(minOf(it, 20)) }, limit = BatchLimit(cap = 4))
        rec.start()
        val deadline = System.currentTimeMillis() + 10_000
        while ("obd_bench" !in sink.streams() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        rec.stop()
        val bench = JSONObject(sink.lines.first { it.first == "obd_bench" }.second).getJSONObject("b")
        assertEquals(4, bench.getInt("chosenBatch"))
        assertEquals(4, bench.getInt("stallLimit"))
        assertTrue(elm.received.filter { it.startsWith("01") }.all { (it.length - 2) / 2 <= 4 })
    }

    private fun benchTrials(sent: List<String>) = sent.count { it == "010C" }

    @Test
    fun aSecondStartTriesTheKnownProtocolFirstAndReusesTheBenchmark() {
        val saved = mutableListOf<ObdProfile>()
        val first = FakeElm()
        runRecorder(first, onProfile = { saved += it }) { s -> s.streams().count { it == "obd:rpm" } >= 5 }
        assertTrue("ATSP0" in first.received)
        assertTrue(benchTrials(first.received) >= 10)
        val p = saved.single()
        assertEquals(6, p.protocol)
        assertEquals("7E8", p.mainEcu)
        assertEquals(0, p.uses)
        assertEquals(p, ObdProfile.parse(p.toJson()))

        val again = mutableListOf<ObdProfile>()
        val second = FakeElm()
        val (_, sink) = runRecorder(second, profile = p, onProfile = { again += it }) { s -> s.streams().count { it == "obd:rpm" } >= 5 }
        assertTrue("sent: ${second.received}", "ATSPA6" in second.received && "ATSP0" !in second.received)
        assertEquals(0, benchTrials(second.received))
        assertTrue(sink.streams().count { it == "obd:rpm" } >= 5)
        assertEquals(1, sink.streams().count { it == "obd_discovery" })
        val bench = JSONObject(sink.lines.first { it.first == "obd_bench" }.second).getJSONObject("b")
        assertTrue(bench.getBoolean("remembered"))
        assertEquals(p.batch, bench.getInt("chosenBatch"))
        assertEquals(listOf(1), again.map { it.uses })
        second.received.forEach { ElmAllowlist.check(it) }
    }

    @Test
    fun aDifferentCarOrAnOldBenchmarkIsMeasuredAgain() {
        val p = ObdProfile(6, "7E8", setOf(0x0C, 0x0D), engineOnly = false, batch = 6)
        for (profile in listOf(p, p.copy(supported = FakeElm().supported, uses = ObdProfile.REBENCH_AFTER))) {
            val saved = mutableListOf<ObdProfile>()
            val fake = FakeElm()
            runRecorder(fake, profile = profile, onProfile = { saved += it }) { s -> s.streams().count { it == "obd:rpm" } >= 5 }
            assertTrue(benchTrials(fake.received) >= 10)
            assertEquals(0, saved.single().uses)
        }
    }
}

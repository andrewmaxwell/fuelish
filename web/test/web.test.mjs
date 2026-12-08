// Checks for the browser modules (no build step, so they're loaded as plain scripts into a VM).
// Run: node --test web/test/*.test.mjs
import { test } from "node:test";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import vm from "node:vm";

const dir = new URL("..", import.meta.url);
export function load(...files) {
  const ctx = vm.createContext({ console, fetch: async () => ({ ok: false }), setTimeout, Promise, Map, Set, Math, Date, JSON });
  for (const f of files) vm.runInContext(readFileSync(new URL(f, dir), "utf8") + "\n;globalThis.__last = 1;", ctx, { filename: f });
  // Top-level const declarations aren't properties of the context; expose them.
  return vm.runInContext("({ Route, Engine, extent, gasAmount, ...(typeof Costs !== 'undefined' ? { Costs } : {}), ...(typeof Repeats !== 'undefined' ? { Repeats } : {}), ...(typeof Cvt !== 'undefined' ? { Cvt } : {}), ...(typeof Coach !== 'undefined' ? { Coach } : {}), ...(typeof Towing !== 'undefined' ? { Towing } : {}), ...(typeof Ribbon !== 'undefined' ? { Ribbon } : {}), ...(typeof Terrain !== 'undefined' ? { Terrain } : {}), ...(typeof Stops !== 'undefined' ? { Stops } : {}), ...(typeof Ideal !== 'undefined' ? { Ideal } : {}), ...(typeof Outings !== 'undefined' ? { Outings } : {}), ...(typeof Insights !== 'undefined' ? { Insights } : {}), ...(typeof Gas !== 'undefined' ? { Gas } : {}) })", ctx);
}
const { Engine, Route, extent } = load("route.js", "engine.js");

// 100 s at 72 km/h, steady fuel 1.2 g/s.
const drive = (fuelUntil = Infinity) =>
  Array.from({ length: 101 }, (_, i) => ({ t: i * 1000, speed: 72, rpm: 1800, ...(i * 1000 <= fuelUntil ? { fuelGs: 1.2 } : {}) }));

test("mpg uses only miles that have fuel readings", () => {
  const full = Engine.summary(drive());
  const half = Engine.summary(drive(50000));
  assert.ok(Math.abs(full.mpg - half.mpg) / full.mpg < 0.05, `${full.mpg} vs ${half.mpg}`);
  assert.ok(half.coverage > 0.45 && half.coverage < 0.6);
  assert.ok(Math.abs(half.galTrip - full.gal) / full.gal < 0.05); // whole-drive gas estimated at the same mpg
  assert.equal(Math.round(half.miles * 1000), Math.round(full.miles * 1000));
});

test("a trimmed engine summary isn't trusted", () => {
  const chunks = [{ meta: { engineFormat: 1, streams: { "obd:rpm": { n: 5 } } } }];
  assert.deepEqual([...Engine.fromChunks(chunks)], []);
  assert.equal(Engine.rawOnly(chunks).length, 1);
});

test("a trimmed track falls back to raw for that chunk only", () => {
  const chunks = [
    { seq: 0, meta: { trackFormat: 2, track: [[1000, 38, -90, 5, 3], [2000, 38.0001, -90, 5, 3]] } },
    { seq: 1, meta: { trackFormat: 2, summaryOmitted: ["track"] } },
  ];
  assert.equal(Route.fromChunks(chunks).length, 2);
  assert.deepEqual(Route.rawChunks(chunks).map((c) => c.seq), [1]);
});

test("summarized and raw engine rows merge in time order without duplicates", () => {
  const m = Engine.merge([{ t: 500, rpm: 1 }, { t: 2500, rpm: 3 }], [{ t: 1500, rpm: 2 }, { t: 2500, rpm: 9 }]);
  assert.deepEqual([...m.map((r) => r.rpm)], [1, 2, 3]);
});

test("a long history doesn't overflow the call stack", () => {
  const rows = Array.from({ length: 200000 }, (_, i) => ({ t: i * 1000, speed: 50, rpm: 2000 + (i % 7), volts: 14, fuelGs: 1 }));
  const e = Engine.summary(rows);
  assert.equal(e.maxRpm, 2006);
  assert.deepEqual([...extent(rows, (r) => r.rpm)], [2000, 2006]);
});

test("parked GPS wander isn't distance", () => {
  const pts = Array.from({ length: 61 }, (_, i) => ({ t: i * 1000, lat: 38 + (i % 2) * 0.0001, lon: -90, v: 0, acc: 100 }));
  assert.equal(Route.summary(pts).miles, 0);
});

test("the phone's per-sample fuel estimate is used, and its fuel-cut share decides cut", () => {
  const [r] = Engine.derive([{ t: 0, maf: 14.08, lambda: 1.5, fuelEstGs: 0.5, cutFrac: 0.5 }]);
  assert.equal(r.fuelGs, 0.5);
  assert.equal(r.cut, true);
});

test("an airflow estimate is corrected by the fuel trims; a car-reported rate isn't", () => {
  const [a, b, c] = Engine.derive([
    { t: 0, maf: 14.08, lambda: 1, stft: 4, ltft: 6 },
    { t: 1000, fuelEstGs: 1, ltft: -40 }, // trims are capped at 25%
    { t: 2000, fuelRateLph: 3.6, stft: 10 },
  ]);
  assert.ok(Math.abs(a.fuelGs - 1.1) < 1e-9);
  assert.ok(Math.abs(b.fuelGs - 0.75) < 1e-9); // stft 4 from 1 s ago still applies: 1 - 40% + 4% → capped
  assert.ok(Math.abs(c.fuelGs - 0.745) < 1e-9);
});

test("braking is reported apart from measured fuel", () => {
  const rows = [{ t: 0, speed: 100, fuelGs: 0.01 }, { t: 1000, speed: 0, fuelGs: 0.01 }];
  const e = Engine.summary(rows);
  assert.ok(e.brakingGalEq > e.gal); // big hard stop with almost no fuel: it can be, so it's not a share of fuel
  assert.equal(e.fuelUse.idle + e.fuelUse.rich <= e.gal, true);
});

const all = load("route.js", "engine.js", "costs.js", "repeats.js", "plot.js", "cvt.js");

test("trip cost adds up its parts and leaves out what's unknown", () => {
  const c = all.Costs.trip({ minutes: 30, miles: 10, gal: 0.3, price: 4 });
  const sum = c.items.reduce((n, i) => n + (i.amount ?? 0), 0);
  assert.ok(Math.abs(c.total - sum) < 1e-9);
  assert.ok(Math.abs(c.items.find((i) => i.key === "fuel").amount - 1.2) < 1e-9);
  assert.ok(Math.abs(c.items.find((i) => i.key === "time").amount - 10) < 1e-9); // half an hour at $20/h
  const none = all.Costs.trip({ minutes: 30, miles: 10, gal: null, price: 4 });
  assert.equal(none.fuelKnown, false);
  const guessed = all.Costs.trip({ minutes: 30, miles: 10, gal: null, price: 4, mpgGuess: 40 });
  assert.equal(guessed.estimated, true);
});

test("the cheapest steady speed moves up when time is worth more", () => {
  const gpm = (mph) => 1 / (45 - Math.abs(mph - 45) * 0.6); // best mpg at 45
  const best = (s) => [...Array(60).keys()].map((i) => i + 15).reduce((a, v) => (all.Costs.perMileAt(v, gpm(v), 4, s).total < all.Costs.perMileAt(a, gpm(a), 4, s).total ? v : a));
  const s0 = { ...all.Costs.DEFAULTS, timePerHour: 0 }, s1 = { ...all.Costs.DEFAULTS, timePerHour: 30 };
  assert.equal(best(s0), 45);
  assert.ok(best(s1) > 45);
});

const path = (lat0, lon0, lat1, lon1, via = 0) => Array.from({ length: 20 }, (_, i) => {
  const f = i / 19;
  return [lat0 + (lat1 - lat0) * f + via * Math.sin(f * Math.PI), lon0 + (lon1 - lon0) * f];
});
const rec = (id, t, p) => ({ id, deviceId: "d", status: "stopped", startedWallMs: t, driveEndWallMs: t + 900000, meta: {}, trip: { meters: 8000, movingMs: 800000, path: p } });

test("repeated trips group by places, and split different roads into routes", () => {
  const home = [38.6, -90.3], work = [38.65, -90.2];
  const recs = [
    rec("a", 1, path(...home, ...work)),
    rec("b", 2, path(home[0] + 0.0005, home[1], ...work)), // parked ~50 m away: same place
    rec("c", 3, path(...home, ...work, 0.02)), // a detour ~2 km off: another route
    rec("d", 4, path(...work, ...home)), // the other direction: another journey
  ];
  const { journeys } = all.Repeats.journeys(recs, [{ lat: home[0], lon: home[1], name: "Home" }]);
  assert.equal(journeys.length, 1);
  const j = journeys[0];
  assert.equal(j.from.name, "Home");
  assert.deepEqual([...j.trips.map((r) => r.id)], ["a", "b", "c"]);
  assert.equal(j.routes.length, 2);
  assert.deepEqual([...j.routes[0].trips.map((r) => r.id)], ["a", "b"]);
  assert.equal(all.Repeats.journeyOf(journeys, "c"), j);
});

test("leaderboard rows rank by gas and estimate gas for trips without engine data", () => {
  const home = [38.6, -90.3], work = [38.65, -90.2];
  const recs = [rec("a", 1, path(...home, ...work)), rec("b", 2, path(...home, ...work)), rec("c", 3, path(...home, ...work))];
  const { journeys } = all.Repeats.journeys(recs);
  const e = (gal) => ({ e: { miles: 5, gal, galTrip: gal, mpg: 5 / gal, coverage: 1, coolant: [85, 90] }, gas: { price: 4 } });
  const rows = all.Repeats.score(journeys[0], new Map([["a", e(0.2)], ["b", e(0.15)]]), (r) => r.driveEndWallMs);
  assert.equal(rows.find((x) => x.r.id === "c").estimated, true);
  assert.equal(rows.find((x) => x.r.id === "b").gal, 0.15);
});

test("cvt: pedal presses are found and measured from a steady pedal", () => {
  const rows = [];
  for (let i = 0; i < 40; i++) {
    const pressed = i >= 10;
    rows.push({ t: i * 1000, speed: 50 + (pressed ? (i - 10) * 2 : 0), rpm: pressed ? Math.min(3500, 1500 + (i - 9) * 600) : 1500, pedal: pressed ? 50 : 25, coolant: 85 });
  }
  const trips = [{ r: { id: "x" }, rows }];
  const { rest } = all.Cvt.seconds(trips);
  const ev = all.Cvt.presses(trips, rest);
  assert.equal(ev.length, 1);
  assert.ok(Math.max(...ev[0].trace.map((p) => p.drpm)) >= 1900);
});

test("an adapter outage lowers coverage against the drive's GPS miles", () => {
  // 100 s at 72 km/h (1.24 mi), but no engine rows at all from 30 s to 92 s.
  const rows = drive().filter((r) => r.t < 30000 || r.t > 92000);
  const e = Engine.summary(rows, { tripMiles: 1.2427 });
  assert.ok(e.coverage < 0.45, `coverage ${e.coverage}`);
  assert.equal(e.extrapolated, true);
  const full = Engine.summary(drive());
  assert.ok(Math.abs(e.galTrip - full.gal) / full.gal < 0.08, `${e.galTrip} vs ${full.gal}`);
  assert.ok(Math.abs(e.mpg - full.mpg) / full.mpg < 0.05);
});

test("seconds with fuel but no speed don't drag mpg down", () => {
  const full = Engine.summary(drive());
  const rows = drive().map((r) => (r.t > 50000 ? { ...r, speed: null } : r));
  const e = Engine.summary(rows, { tripMiles: full.miles });
  assert.ok(Math.abs(e.mpg - full.mpg) / full.mpg < 0.05, `${e.mpg} vs ${full.mpg}`);
  assert.ok(e.coverage < 0.6);
});

test("extrapolated fuel is flagged as an estimate in the cost", () => {
  const c = all.Costs.trip({ minutes: 2, miles: 1.24, gal: 0.035, price: 4, extrapolated: true });
  assert.equal(c.estimated, true);
  assert.match(c.items[0].note, /extrapolated/);
});

test("a cold start without a comparable warm baseline is unknown, not zero", () => {
  const cold = { r: { id: "c" }, rows: Array.from({ length: 60 }, (_, i) => ({ t: i * 1000, coolant: i < 50 ? 20 + i : 85, speed: 40, rpm: 1500, fuelGs: 1 })) };
  const warmFew = { r: { id: "w" }, rows: [{ t: 0, coolant: 85, speed: 40, rpm: 1500, fuelGs: 0.8 }, { t: 1000, coolant: 85, speed: 40, rpm: 1500, fuelGs: 0.8 }] };
  const res = all.Costs.coldStarts([cold, warmFew]);
  assert.equal(res.length, 0);
  assert.equal(res.unmatched, 1);
});

test("a cold start that ends before warming up is counted as a short trip, its whole length", () => {
  // Warm baseline: 40 km/h steady at 0.8 g/s. A short trip: the same speed at 1.0 g/s, ending at 60 °C.
  const warm = { r: { id: "w" }, rows: Array.from({ length: 60 }, (_, i) => ({ t: i * 1000, coolant: 85, speed: 40, rpm: 1500, fuelGs: 0.8 })) };
  const short = { r: { id: "s" }, gas: { price: 3 }, rows: Array.from({ length: 300 }, (_, i) => ({ t: i * 1000, coolant: 20 + i * 0.135, speed: 40, rpm: 1500, fuelGs: 1 })) };
  const warmsUp = { r: { id: "c" }, rows: Array.from({ length: 60 }, (_, i) => ({ t: i * 1000, coolant: i < 50 ? 20 + i : 85, speed: 40, rpm: 1500, fuelGs: i < 50 ? 1 : 0.8 })) };
  const res = all.Costs.coldStarts([warm, short, warmsUp]);
  assert.deepEqual([...res.map((x) => x.t.r.id)], ["c"]);
  assert.equal(res.short.length, 1);
  const s = res.short[0];
  assert.equal(s.t.r.id, "s");
  assert.ok(Math.abs(s.extraShare - 0.25) < 1e-9, String(s.extraShare));
  assert.equal(s.ms, 299000);
  assert.ok(s.endCoolant < 80);
  // 299 s × 0.2 g/s extra.
  assert.ok(Math.abs(s.extraGal - (299 * 0.2) / 745 / 3.78541) < 1e-9, String(s.extraGal));
});

test("unrelated loops from home aren't one leaderboard; a repeated loop is", () => {
  const home = [38.6, -90.3];
  const loop = (id, t, bend, far) => rec(id, t, Array.from({ length: 20 }, (_, i) => {
    const f = Math.sin((i / 19) * Math.PI);
    return [home[0] + far * f, home[1] + bend * f];
  }));
  const { journeys } = all.Repeats.journeys([loop("a", 1, 0.01, 0.01), loop("b", 2, -0.2, 0.3), loop("c", 3, 0.01, 0.01)]);
  assert.equal(journeys.length, 1);
  assert.deepEqual([...journeys[0].trips.map((r) => r.id)], ["a", "c"]);
  assert.equal(journeys[0].routes[0].n, "A");
});

test("cvt: a press is timed from the second that shows it", () => {
  const rows = [];
  for (let i = 0; i < 40; i++) {
    const pressed = i >= 10;
    rows.push({ t: i * 1000, speed: 50 + (pressed ? (i - 10) * 2 : 0), rpm: pressed ? 2500 : 1500, pedal: pressed ? 50 : 25 });
  }
  const trips = [{ r: { id: "x" }, rows }];
  const ev = all.Cvt.presses(trips, all.Cvt.seconds(trips).rest);
  assert.equal(ev[0].t, 10000);
  assert.equal(ev[0].trace.find((p) => p.dt === 0).drpm, 1000);
  assert.equal(ev[0].trace.find((p) => p.dt === -1).drpm, 0);
});

// A drive that speeds up and slows down, as GPS points (m/s) and engine rows (km/h) shifted by `lagMs`.
function wavy(lagMs) {
  const v = (t) => 15 + 10 * Math.sin(t / 20000);
  const pts = Array.from({ length: 600 }, (_, i) => ({ t: i * 1000, lat: 38 + i * 1e-4, lon: -90, v: v(i * 1000), acc: 4, brg: 0 }));
  const rows = Array.from({ length: 600 }, (_, i) => ({ t: i * 1000 + 500, speed: v(i * 1000 + 500 - lagMs) * 3.6 }));
  return { pts, rows };
}

test("engine rows are moved onto GPS time by the measured lag", () => {
  const { Engine } = load("route.js", "engine.js");
  const { pts, rows } = wavy(2000);
  Engine.calibrate(rows, pts);
  assert.equal(rows.shiftMs, 2000);
  assert.equal(rows[0].t, -1500);
  const { pts: p2, rows: r2 } = wavy(0);
  Engine.calibrate(r2, p2);
  assert.equal(r2.shiftMs, 0);
});

test("merged rows aren't shifted or scaled twice", () => {
  const { Engine } = load("route.js", "engine.js");
  const { pts, rows } = wavy(2000);
  for (const r of rows) r.speed *= 0.98;
  Engine.calibrate(rows, pts);
  const t0 = rows[0].t, s0 = rows[0].speed;
  const merged = Engine.merge(rows.slice(0, 300), rows.slice(300));
  Engine.calibrate(merged, pts);
  assert.equal(merged[0].t, t0);
  assert.equal(merged[0].speed, s0);
});

test("a half-turn bearing flip at walking pace isn't a corner", () => {
  const { Route } = load("route.js", "engine.js");
  const pts = Route.fromChunks([{ meta: { trackFormat: 2, track: [
    [0, 38, -90, 1, 3, 39], [1000, 38.00001, -90, 2.2, 3, 39], [2000, 38.00003, -90, 4.5, 3, 215], [3000, 38.00008, -90, 6, 3, 214],
  ] } }]);
  assert.ok(pts.every((p) => p.side == null), JSON.stringify(pts.map((p) => p.side)));
});

test("braking: a hard stop from speed is one event, worth the energy the brakes threw away", () => {
  const { Coach } = load("route.js", "engine.js", "coach.js");
  // 60 s at 25 m/s, a stop at 4 m/s² to 0, then 30 s stopped.
  const pts = [];
  let v = 25, t = 0;
  for (let i = 0; i < 60; i++) pts.push({ t: (t += 1000), v });
  while (v > 0) { v = Math.max(0, v - 4); pts.push({ t: (t += 1000), v }); }
  for (let i = 0; i < 30; i++) pts.push({ t: (t += 1000), v: 0 });
  const br = Coach.braking(pts, "2016 Honda Civic LX 2.0L");
  assert.equal(br.events.length, 1);
  assert.ok(br.events[0].fromMph > 50 && br.events[0].toMph < 1);
  // ½mv² = 425 kJ; / (118 MJ/gal × 25%) = 0.0144 gal, less a little for drag and rolling.
  assert.ok(br.galEq > 0.012 && br.galEq < 0.0145, String(br.galEq));
});

test("minute marks count on through several trips in order", () => {
  // Two trips of 90 s each, an hour apart: marks at 1, 2 and 3 minutes of driving, not 1 and 1.
  const leg = (trip, t0) => Array.from({ length: 91 }, (_, i) => ({ t: t0 + i * 1000, lat: 38 + (t0 + i) * 1e-6, lon: -90, v: 10, trip }));
  const marks = Route.minuteMarks([...leg(0, 0), ...leg(1, 3600000)]);
  assert.equal(marks.map((m) => m.n).join(), "1,2,3");
});

test("cost view: a thirsty stretch reads above usual for its speed, coasting below", () => {
  const { Engine } = load("route.js", "engine.js");
  // 120 s at 96 km/h on 1.5 g/s, then 30 s at 3 g/s (a climb), then 30 s coasting with the fuel cut.
  const rows = Array.from({ length: 180 }, (_, i) => ({ t: i * 1000, speed: 96, fuelGs: i >= 120 && i < 150 ? 3 : i >= 150 ? 0 : 1.5 }));
  Engine.relCost(Engine.smoothMpg(rows));
  assert.ok(Math.abs(rows[50].rel - 1) < 0.15, String(rows[50].rel)); // the usual
  assert.ok(rows[135].rel > 1.6, String(rows[135].rel));
  assert.ok(rows[165].rel < 0.1, String(rows[165].rel));
  // A 5 s burst is averaged into its stretch instead of painting its own spot.
  const burst = Array.from({ length: 120 }, (_, i) => ({ t: i * 1000, speed: 96, fuelGs: i >= 60 && i < 65 ? 3 : 1.5 }));
  Engine.relCost(Engine.smoothMpg(burst));
  assert.ok(burst[62].rel < 1.3, String(burst[62].rel));
  const slow = [{ t: 0, speed: 2, fuelGs: 0.3 }, { t: 1000, speed: 2, fuelGs: 0.3 }];
  Engine.relCost(Engine.smoothMpg(slow));
  assert.equal(slow[1].rel, null);
});

test("minute marks fall where each minute ends, spaced by speed; gas marks by fuel used", () => {
  const { Route } = load("route.js", "engine.js");
  // 3 min heading east: the first at 10 m/s, then 30 m/s. One fix a second.
  const pts = [];
  let lon = -90;
  for (let i = 0; i <= 180; i++) {
    const v = i <= 60 ? 10 : 30;
    if (i) lon += v / (111320 * Math.cos((38 * Math.PI) / 180));
    pts.push({ t: i * 1000, lat: 38, lon, v, eng: { fuelGs: i <= 60 ? 1 : 3 } });
  }
  const m = Route.minuteMarks(pts);
  assert.equal(m.map((x) => x.n).join(), "1,2,3");
  const gap = (a, b) => Route.haversine(a.lat, a.lon, b.lat, b.lon);
  assert.ok(Math.abs(gap(pts[0], m[0]) - 600) < 3, String(gap(pts[0], m[0]))); // within the test's rough degrees-to-meters
  assert.ok(Math.abs(gap(m[0], m[1]) - 1800) < 5);
  assert.ok(Math.abs(m[0].brg - 90) < 1); // heading east, from the route itself
  // Gas: 60 g, then 360 g over two minutes: 420 g ≈ 0.149 gal ≈ $0.45 at $3: 5¢ marks, 8 of them.
  const g = Route.gasMarks(pts, 3);
  assert.equal(g.unit, "$");
  assert.equal(g.step, 0.05);
  assert.equal(g.marks.length, 8);
  assert.equal(Route.gasMarks(pts.map((p) => ({ ...p, eng: null })), 3), null);
});

test("weighs trucks named by the VIN decoder as trucks", () => {
  for (const v of ["2019 RAM 1500 5.7L", "2021 Ford F-150 3.5L", "2018 Toyota Tacoma 3.5L", "Dad's truck"]) assert.equal(Engine.physics.massKg(v), 2600, v);
  assert.equal(Engine.physics.massKg("2016 Honda Civic 2.0L"), 1360);
  assert.equal(Engine.physics.massKg("2020 Toyota Camry 2.5L"), 1500);
  assert.equal(Engine.physics.massKg("2022 Hyundai Tramonto"), 1500); // "ram" inside a word isn't a Ram
});

// A trip's fuel profile: `secs` in each of a few highway and town bins, burning `rate` g/s.
const profile = (rate, secs = 200) => ({ v: 1, b: { "9|1": [secs, rate * secs], "5|1": [secs, rate * 0.8 * secs], "5|2": [secs / 2, rate * 1.5 * (secs / 2)] } });
const truckTrip = (id, rate, start, extra = {}) => ({ id, deviceId: "d", status: "stopped", startedWallMs: start, endedWallMs: start + 600000, meta: { vehicle: "2018 RAM 1500" }, fuelProfile: profile(rate), ...extra });

test("towing is told apart from the same truck's ordinary trips", () => {
  const { Towing } = load("route.js", "engine.js", "towing.js");
  const day = 86400000;
  const recs = [
    truckTrip("a", 2.0, 1 * day), truckTrip("b", 2.1, 2 * day), truckTrip("c", 1.9, 3 * day),
    truckTrip("tow1", 3.4, 4 * day), truckTrip("tow2", 3.2, 5 * day),
    // A short stop for fuel right after towing: too short to judge, so it follows the trip before.
    truckTrip("fuel", 3.0, 5 * day + 700000, { fuelProfile: profile(3.0, 20) }),
  ];
  Towing.mark(recs, {});
  assert.deepEqual(recs.map((r) => [r.id, r.towing]), [["a", false], ["b", false], ["c", false], ["tow1", true], ["tow2", true], ["fuel", true]]);
  assert.equal(recs.find((r) => r.id === "tow1").towingSource, "detected");
  assert.equal(recs.find((r) => r.id === "fuel").towingSource, "before");
  // A correction wins.
  Towing.mark(recs, { tow2: false });
  assert.equal(recs.find((r) => r.id === "tow2").towing, false);
  assert.equal(recs.find((r) => r.id === "tow2").towingSource, "you");
});

test("a truck that mostly tows still finds its unloaded trips", () => {
  const { Towing } = load("route.js", "engine.js", "towing.js");
  const recs = [1, 2, 3, 4].map((i) => truckTrip(`t${i}`, 3.3 + i * 0.05, i * 1e8)).concat([truckTrip("u1", 2.0, 9e8), truckTrip("u2", 2.1, 10e8)]);
  Towing.mark(recs, {});
  assert.deepEqual(recs.filter((r) => r.towing).map((r) => r.id).sort(), ["t1", "t2", "t3", "t4"]);
});

test("nothing to compare with, or no engine data: not towing", () => {
  const { Towing } = load("route.js", "engine.js", "towing.js");
  const recs = [truckTrip("only", 3.0, 1), { id: "civic", deviceId: "d2", status: "stopped", startedWallMs: 5, meta: { vehicle: "2016 Honda Civic" } }];
  Towing.mark(recs, {});
  assert.deepEqual(recs.map((r) => r.towing), [false, false]);
});

test("each trip is costed with its driver's time and its vehicle's per-mile costs", () => {
  const { Costs } = load("route.js", "engine.js", "costs.js");
  Costs.use({ timePerHour: 20, wearPerMile: 0.09 }, { "2016 Honda Civic": { wearPerMile: 0.08 } }, { dad: { timePerHour: 40 } });
  const civic = Costs.forTrip({ userId: "me", meta: { vehicle: "2016 Honda Civic" } });
  const truck = Costs.forTrip({ userId: "dad", meta: { vehicle: "2018 RAM 1500" } });
  assert.equal(civic.wearPerMile, 0.08);
  assert.equal(civic.timePerHour, 20); // no time of their own: the shared starting value
  assert.equal(truck.timePerHour, 40);
  assert.equal(truck.wearPerMile, 0.13); // a pickup's own starting point, not the sedan's
  assert.ok(Costs.trip({ minutes: 60, miles: 50, gal: 2, price: 3 }, truck).total > Costs.trip({ minutes: 60, miles: 50, gal: 2, price: 3 }, civic).total);
});

test("the cost ribbon splits every gram of a drive's gas by cause", () => {
  const { Ribbon } = load("route.js", "engine.js", "ribbon.js");
  // 30 s standing at idle, 15 s speeding up to 20 m/s, 90 s cruising, then coasting with fuel cut.
  const pts = [];
  let lat = 38.6, v = 0;
  for (let s = 0; s < 150; s++) {
    const a = s >= 30 && s < 45 ? 20 / 15 : s >= 135 ? -0.5 : 0;
    const fuel = s < 30 ? 0.15 : s < 45 ? 0.6 + 0.004 * 1500 * a * v / 100 : s < 135 ? 0.3 + 0.0006 * v * v : 0;
    pts.push({ t: s * 1000, lat, lon: -90.3, v, a, eng: { fuelGs: fuel, rpm: 900, cut: s >= 135 } });
    v = Math.max(0, v + a);
    lat += v / 111320;
  }
  const d = Ribbon.decompose(pts, { vehicle: "2016 Honda Civic 2.0L" });
  const burned = pts.slice(0, -1).reduce((g, p) => g + p.eng.fuelGs, 0);
  const split = Object.values(d.totals).reduce((g, x) => g + x, 0);
  assert.ok(Math.abs(split - burned) < 1e-9, `${split} vs ${burned}`);
  // Standing still includes pulling away below 4.5 mph: that gas belongs to the stop, not the road.
  const slow = pts.slice(0, -1).filter((p) => p.v < 2).reduce((g, p) => g + p.eng.fuelGs, 0);
  assert.ok(Math.abs(d.totals.idle - slow) < 1e-9, `idle ${d.totals.idle} vs ${slow}`);
  assert.equal(d.stops.length, 1);
  assert.ok(d.totals.accel > 0 && d.totals.air > 0 && d.totals.roll > 0);
  // Cruising has a band; standing still and coasting with fuel cut have no gas per mile.
  assert.ok(d.perMile[100] > 0);
  assert.equal(d.lanes[10], null);
  assert.ok(d.perMile[145] < 1e-9);
  // Speeding up is a bigger share of the band while speeding up than while cruising.
  const accel = Ribbon.CAUSES.findIndex((c) => c.key === "accel");
  const share = (i) => d.lanes[i][accel] / d.perMile[i];
  assert.ok(share(40) > share(100) + 0.1, `${share(40)} vs ${share(100)}`);
});

test("grades come from the ground's height along the road, one trip at a time", () => {
  const { Terrain } = load("route.js", "engine.js", "terrain.js");
  // 1 km due north, a fix every 10 m: flat for 300 m, 5% up for 400 m, flat again. Then a second trip
  // starting 100 m higher, which mustn't read as a cliff.
  const pts = [], h = [];
  for (let i = 0; i <= 100; i++) {
    pts.push({ t: i * 1000, lat: 38.6 + (i * 10) / 111195, lon: -90.3 });
    h.push(150 + 0.05 * Math.min(400, Math.max(0, i * 10 - 300)));
  }
  for (let i = 0; i <= 20; i++) {
    pts.push({ t: 200000 + i * 1000, lat: 38.7 + (i * 10) / 111195, lon: -90.3, trip: 1 });
    h.push(300);
  }
  const g = Terrain.grades(pts, Float64Array.from(h));
  assert.ok(Math.abs(g[50] - 0.05) < 0.005, `mid-climb ${g[50]}`);
  assert.ok(Math.abs(g[15]) < 0.005 && Math.abs(g[90]) < 0.005, `flat ${g[15]} ${g[90]}`);
  assert.ok(Math.abs(g[0]) < 0.005); // one-sided at the start of a trip
  assert.ok(g.slice(101).every((x) => x == null || Math.abs(x) < 0.005), "the second trip is flat");
});

test("with grades, climbing gets its own lane and downhills count as saved", () => {
  const { Ribbon } = load("route.js", "engine.js", "terrain.js", "ribbon.js");
  // 20 m/s throughout: 60 s up a 4% grade (fuel up with it), then 60 s down 4% (fuel cut).
  const pts = [];
  let lat = 38.6;
  for (let s = 0; s < 120; s++) {
    const up = s < 60;
    pts.push({ t: s * 1000, lat, lon: -90.3, v: 20, a: 0, grade: up ? 0.04 : -0.04, eng: { fuelGs: up ? 2.2 : 0, rpm: 1800, cut: !up } });
    lat += 20 / 111195;
  }
  const d = Ribbon.decompose(pts, { vehicle: "2016 Honda Civic 2.0L" });
  assert.ok(d.hasGrades);
  assert.ok(d.totals.climb > d.totals.other, `climb ${d.totals.climb} vs other ${d.totals.other}`);
  assert.ok(d.totals.downhill > 0);
  const burned = pts.slice(0, -1).reduce((g, p) => g + p.eng.fuelGs, 0);
  const split = ["base", "roll", "air", "climb", "accel", "other", "idle"].reduce((g, k) => g + d.totals[k], 0);
  assert.ok(Math.abs(split - burned) < 1e-9);
  assert.ok(Ribbon.legendHtml(d, 3).includes("Climbing"));
  // Without grades, climbs are in "Hills & other" and there's no Climbing row.
  for (const p of pts) p.grade = null;
  const flat = Ribbon.decompose(pts, { vehicle: "2016 Honda Civic 2.0L" });
  assert.equal(flat.totals.climb, 0);
  assert.ok(!Ribbon.legendHtml(flat, 3).includes("Climbing") && Ribbon.legendHtml(flat, 3).includes("Hills & other"));
});

test("a stop costs its wait, the gas to get going again, and the time lost against carrying on", () => {
  const { Ribbon, Stops } = load("route.js", "engine.js", "ribbon.js", "stops.js");
  // Idle 10 s at the start, cruise 15 m/s for 40 s, brake to a stop over 5 s, wait 20 s, speed back
  // up over 10 s, cruise 40 s, then park and idle 10 s at the end.
  const plan = [[10, 0], [40, 15], [5, -3], [20, 0], [10, 1.5], [40, 15], [5, -3], [10, 0]];
  const pts = [];
  let lat = 38.6, v = 0, t = 0;
  for (const [n, x] of plan) {
    for (let k = 0; k < n; k++) {
      const a = Math.abs(x) < 4 ? x : 0;
      if (Math.abs(x) >= 4) v = x;
      pts.push({ t: t * 1000, lat, lon: -90.3, v, a, eng: { fuelGs: a > 0 ? 2.5 : v > 0 ? 1 : 0.15, rpm: 900, cut: false } });
      v = Math.max(0, v + a);
      lat += v / 111195;
      t++;
    }
  }
  const evs = Stops.events(pts, Ribbon.decompose(pts, { vehicle: "2016 Honda Civic 2.0L" }));
  assert.equal(evs.length, 1); // the start and the end aren't stops
  const [e] = evs;
  assert.ok(e.waitMs >= 20000 && e.waitMs < 26000, `wait ${e.waitMs}`);
  assert.ok(e.lostMs > e.waitMs, `lost ${e.lostMs} vs wait ${e.waitMs}`); // slowing and speeding up lose time too
  assert.ok(e.goG > 0 && e.idleG > 0 && Math.abs(e.g - e.goG - e.idleG) < 1e-9);
  // Two stops a car length apart are one place; one 200 m away is another.
  const places = Stops.places([
    { ...e, trip: "a", price: 3 },
    { ...e, lat: e.lat + 0.00005, trip: "b", price: 3 },
    { ...e, lat: e.lat + 0.002, trip: "b", price: 3 },
  ]);
  assert.equal(places.length, 2);
  assert.equal(places[0].n, 2);
  assert.equal(places[0].trips.size, 2);
});

test("a pause just after setting off (backing out, the garage door) isn't a stop", () => {
  const { Ribbon, Stops } = load("route.js", "engine.js", "ribbon.js", "stops.js");
  // Idle 10 s, roll 5 s at 4 m/s (20 m), wait 15 s, then drive off and park 800 m on.
  const plan = [[10, 0], [5, 4], [15, 0], [10, 1.5], [50, 15], [5, -3], [10, 0]];
  const pts = [];
  let lat = 38.6, v = 0, t = 0;
  for (const [n, x] of plan) {
    for (let k = 0; k < n; k++) {
      const a = Math.abs(x) < 4 ? x : 0;
      if (Math.abs(x) >= 4) v = x;
      if (x === 0) v = 0;
      pts.push({ t: t * 1000, lat, lon: -90.3, v, a, eng: { fuelGs: a > 0 ? 2.5 : v > 0 ? 1 : 0.15, rpm: 900, cut: false } });
      v = Math.max(0, v + a);
      lat += v / 111195;
      t++;
    }
  }
  const d = Ribbon.decompose(pts, { vehicle: "2016 Honda Civic 2.0L" });
  assert.ok(d.stops.some((s) => s.i0 > 5 && s.ms >= 10000), "the pause is seen as a standstill");
  assert.equal(Stops.events(pts, d).length, 0);
});

test("barometer heights follow the road, drop cabin pressure jumps, and take their drift from the ground", () => {
  const { Terrain } = load("route.js", "engine.js", "terrain.js");
  // 2 km north at 20 m/s, one fix a second: the road climbs 30 m over the middle kilometer. The
  // barometer drifts (weather) and jumps 0.4 hPa (about 3.5 m) once when the fan comes on.
  const pts = [], dem = [];
  const roadAt = (m) => 100 + 30 * Math.min(1, Math.max(0, (m - 500) / 1000));
  const hPaAt = (alt) => 1013.25 * (1 - alt / 44330) ** 5.255;
  for (let s = 0; s <= 100; s++) {
    const m = s * 20, alt = roadAt(m);
    pts.push({ t: s * 1000, lat: 38.6 + m / 111195, lon: -90.3, baro: hPaAt(alt) + 0.002 * s + (s >= 40 ? -0.4 : 0) });
    dem.push(alt + (s === 50 ? -12 : 0)); // the ground under a bridge at s = 50
  }
  const h = Terrain.baroHeights(pts, Float64Array.from(dem));
  for (const s of [0, 30, 45, 50, 70, 100]) assert.ok(Math.abs(h[s] - roadAt(s * 20)) < 1.5, `at ${s}: ${h[s]} vs ${roadAt(s * 20)}`);
  // Uncorrected, the jump would have read as a 3.5 m step at s = 40.
  const g = Terrain.grades(pts, h);
  assert.ok(Math.abs(g[60] - 0.03) < 0.006, `climb ${g[60]}`);
  assert.ok(Math.abs(g[10]) < 0.006, `flat ${g[10]}`);
});

test("a second without a fuel reading doesn't break the band; a long dropout does", () => {
  const { Ribbon } = load("route.js", "engine.js", "ribbon.js");
  const pts = [];
  let lat = 38.6;
  for (let s = 0; s < 60; s++) {
    const missing = s === 20 || (s >= 35 && s < 50); // one second, then 15 s without fuel
    pts.push({ t: s * 1000, lat, lon: -90.3, v: 15, a: 0, eng: { fuelGs: missing ? null : 1, rpm: 1800, cut: false } });
    lat += 15 / 111195;
  }
  const d = Ribbon.decompose(pts, { vehicle: "2016 Honda Civic 2.0L" });
  assert.ok(d.lanes[20] && Math.abs(d.perMile[20] - d.perMile[15]) / d.perMile[15] < 0.05, "filled from its neighbors");
  assert.equal(d.lanes[42], null); // nothing within ±4 s: no width
});

// ---------- the driving score (the ideal drive) ----------

// A drive from speeds (m/s, one a second) with fuel from the same physics the ideal uses, 10% thirstier.
function idealDrive(speeds, fit) {
  const m = 1360, cda = 0.68;
  const pts = speeds.map((v, i) => ({ t: i * 1000, trip: 0, v, eng: {} }));
  for (let i = 0; i < pts.length - 1; i++) {
    const a = pts[i].v, b = pts[i + 1].v, vb = (a + b) / 2, acc = b - a;
    const P = (acc > 0 ? 1.05 : 1) * m * acc * vb + 0.012 * m * 9.80665 * vb + 0.5 * 1.2 * cda * vb ** 3;
    pts[i].eng.fuelGs = vb < 2 ? 0.2 : P > 0 ? (fit.b + fit.k * P) * 1.1 : 0;
  }
  return pts;
}
function idealSpeeds({ cruiseMph = 75, brakeG = 0.35, waitS = 40 } = {}) {
  const sp = [], mps = 0.44704;
  const ramp = (from, to, g) => { const st = Math.sign(to - from) * g * 9.80665; for (let x = from; (to - x) * Math.sign(st) > 0;) { x = st > 0 ? Math.min(to, x + st) : Math.max(to, x + st); sp.push(x); } };
  const hold = (x, s) => { for (let i = 0; i < s; i++) sp.push(x); };
  hold(0, 5); ramp(0, cruiseMph * mps, 0.2); hold(cruiseMph * mps, 300); ramp(cruiseMph * mps, 0, brakeG); hold(0, waitS);
  ramp(0, 35 * mps, 0.15); hold(35 * mps, 60); ramp(35 * mps, 0, brakeG); hold(0, 3);
  return sp;
}
const FIT = { b: 0.25, k: 1 / (0.25 * 42000), idleGs: 0.2 };

test("driving score: the lines add up to actual minus ideal, and it never outruns the driver", () => {
  const { Ideal } = load("route.js", "engine.js", "ideal.js");
  const pts = idealDrive(idealSpeeds(), FIT);
  const r = Ideal.plan(pts, FIT, { vehicle: "Honda Civic", richGal: 0.002, price: 3.2, timePerHour: 20 });
  const sum = r.lines.reduce((s, l) => s + l.gal, 0);
  assert.ok(Math.abs(r.actual.gal - r.ideal.gal - sum) < 1e-9);
  assert.ok(r.ratio > 1.05, `${r.ratio}`);
  assert.equal(r.cruiseMph, 70); // time at $20/h makes faster cheaper; the ideal keeps to 70
  assert.ok(r.lines.find((l) => l.key === "speed").gal > 0.01);
  assert.ok(r.lines.find((l) => l.key === "smooth").gal > 0.002);
  assert.ok(Math.abs(r.lines.find((l) => l.key === "rich").gal - 0.002) < 1e-9);
  pts.forEach((p, i) => assert.ok(r.speedProfile[i] <= p.v + 1e-9));
  assert.ok(Math.abs(r.fitScale - 1.1) < 0.01); // the fit is scaled to the measured fuel
});

test("a gentle drive under the cruising speed is close to its ideal; a hard one isn't", () => {
  const { Ideal } = load("route.js", "engine.js", "ideal.js");
  const gentle = Ideal.plan(idealDrive(idealSpeeds({ cruiseMph: 60, brakeG: 0.07 }), FIT), FIT, { vehicle: "Honda Civic", price: 3.2, timePerHour: 20 });
  const hard = Ideal.plan(idealDrive(idealSpeeds({ cruiseMph: 80, brakeG: 0.4 }), FIT), FIT, { vehicle: "Honda Civic", price: 3.2, timePerHour: 20 });
  assert.ok(gentle.ratio < 1.01, `${gentle.ratio}`);
  assert.ok(hard.ratio > gentle.ratio + 0.05, `${hard.ratio} vs ${gentle.ratio}`);
});

test("lost time comes off a short wait, but not off a long one or the arrival", () => {
  const { Ideal } = load("route.js", "engine.js", "ideal.js");
  const short = Ideal.plan(idealDrive(idealSpeeds({ waitS: 60 }), FIT), FIT, { vehicle: "Honda Civic", price: 3.2, timePerHour: 20 });
  const long = Ideal.plan(idealDrive(idealSpeeds({ waitS: 240 }), FIT), FIT, { vehicle: "Honda Civic", price: 3.2, timePerHour: 20 });
  assert.ok(Math.abs(short.lines.find((l) => l.key === "speed").secs) < 1); // 75 → 70 absorbed by the light
  assert.ok(long.lines.find((l) => l.key === "speed").secs < -10);
  // The long wait idles past a minute: the ideal switches off.
  assert.ok(long.lines.find((l) => l.key === "idle").gal > short.lines.find((l) => l.key === "idle").gal);
});

test("a hard start doesn't make the ideal cost more: no line comes out negative", () => {
  const { Ideal } = load("route.js", "engine.js", "ideal.js");
  // Away from a light at 0.45 g to 45 mph, gentle braking, and a stop longer than a red light (so
  // time lost can't come off it).
  const sp = [], mps = 0.44704;
  for (let i = 0; i < 5; i++) sp.push(0);
  for (let x = 0; x < 45 * mps;) { x = Math.min(45 * mps, x + 0.45 * 9.80665); sp.push(x); }
  for (let i = 0; i < 200; i++) sp.push(45 * mps);
  for (let x = 45 * mps; x > 0;) { x = Math.max(0, x - 0.06 * 9.80665); sp.push(x); }
  for (let i = 0; i < 200; i++) sp.push(0);
  const r = Ideal.plan(idealDrive(sp, FIT), FIT, { vehicle: "Honda Civic", price: 3.2, timePerHour: 20 });
  for (const l of r.lines) assert.ok(l.gal >= -1e-12, `${l.key} ${l.gal}`);
  assert.ok(Math.abs(r.actual.gal - r.ideal.gal - r.lines.reduce((s, l) => s + l.gal, 0)) < 1e-9);
});

test("the ideal drive needs fuel readings over most of the drive", () => {
  const { Ideal } = load("route.js", "engine.js", "ideal.js");
  const pts = idealDrive(idealSpeeds(), FIT);
  pts.slice(0, 300).forEach((p) => { delete p.eng.fuelGs; });
  assert.equal(Ideal.plan(pts, FIT, { vehicle: "Honda Civic" }), null);
});

test("a wait with the engine off isn't idling the ideal could save", () => {
  const { Ideal } = load("route.js", "engine.js", "ideal.js");
  const pts = idealDrive([...idealSpeeds(), ...Array(300).fill(0)], FIT);
  const on = Ideal.plan(pts, FIT, { vehicle: "Honda Civic" });
  pts.slice(-290).forEach((p) => { delete p.eng.fuelGs; }); // engine off after arriving
  const off = Ideal.plan(pts, FIT, { vehicle: "Honda Civic" });
  assert.ok(on.lines.find((l) => l.key === "idle").gal > 0.01);
  assert.ok(off.lines.find((l) => l.key === "idle").gal < 0.002, `${off.lines.find((l) => l.key === "idle").gal}`);
  assert.ok(Math.abs(off.actual.gal - off.ideal.gal - off.lines.reduce((s, l) => s + l.gal, 0)) < 1e-9);
});

// ---------- outings ----------

{
  const { Outings } = load("route.js", "engine.js", "outings.js");
  const HOME = [38.79, -90.35], SHOP = [38.80, -90.33], AUNT = [38.95, -90.6], PARK = [38.75, -90.4];
  const at = (h, m = 0) => +new Date(2026, 10, 4, h, m);
  let n = 0;
  // A trip from one place to another (2 km+ apart), starting at hour h and taking 10 minutes.
  const trip = (from, to, h, m = 0, extra = {}) => ({
    id: `t${n++}`, deviceId: "phone", status: "stopped", startedWallMs: at(h, m), endedWallMs: at(h, m + 10),
    trip: { meters: 3000, path: [from, [(from[0] + to[0]) / 2 + 0.01, (from[1] + to[1]) / 2], to] }, ...extra,
  });
  const ids = (os) => Array.from(os, (o) => o.map((r) => r.id).join("+"));

  test("out and back the same day is one outing, however long you stayed", () => {
    const a = trip(HOME, AUNT, 10), b = trip(AUNT, HOME, 17);
    assert.deepEqual(ids(Outings.group([b, a])), [`${a.id}+${b.id}`]);
    assert.equal(Outings.parkedMs([a, b]), at(17) - at(10, 10));
  });

  test("two errands from home stay two outings", () => {
    const os = Outings.group([trip(HOME, SHOP, 9), trip(SHOP, HOME, 11), trip(HOME, PARK, 16), trip(PARK, HOME, 19)]);
    assert.equal(os.length, 2);
    assert.ok(os.every((o) => o.length === 2));
  });

  test("a chain of stops that ends back home is one outing", () => {
    const os = Outings.group([trip(HOME, SHOP, 9), trip(SHOP, PARK, 11), trip(PARK, HOME, 14)]);
    assert.equal(os.length, 1);
  });

  test("not back the same day, not one outing", () => {
    const a = trip(HOME, AUNT, 18), b = { ...trip(AUNT, HOME, 9), startedWallMs: at(9) + 86400000, endedWallMs: at(9, 10) + 86400000 };
    assert.equal(Outings.group([a, b]).length, 2);
  });

  test("a trip that doesn't start where the last one ended breaks the round trip", () => {
    assert.equal(Outings.group([trip(HOME, AUNT, 9), trip(SHOP, HOME, 15)]).length, 2);
  });

  test("a loop from home doesn't swallow the next round trip", () => {
    const os = Outings.group([trip(HOME, HOME, 8), trip(HOME, SHOP, 12), trip(SHOP, HOME, 15)]);
    assert.deepEqual(Array.from(os, (o) => o.length), [1, 2]);
  });

  test("a recording that never moved doesn't break a round trip", () => {
    const blip = { ...trip(AUNT, AUNT, 13), trip: { meters: 0, path: [AUNT] } };
    assert.equal(Outings.group([trip(HOME, AUNT, 9), blip, trip(AUNT, HOME, 16)]).length, 1);
  });

  test("different phones never share an outing", () => {
    assert.equal(Outings.group([trip(HOME, AUNT, 9), trip(AUNT, HOME, 15, 0, { deviceId: "other" })]).length, 2);
  });

  test("a trip still recording isn't joined to", () => {
    assert.equal(Outings.group([trip(HOME, AUNT, 9, 0, { status: "recording" }), trip(AUNT, HOME, 15)]).length, 2);
  });

  test("back-to-back trips still join without coming home", () => {
    assert.equal(Outings.group([trip(HOME, SHOP, 9), trip(SHOP, PARK, 9, 20)]).length, 1);
  });
}

test("trends add trips up by week and month, and a week's score weighs trips by their gas", () => {
  const { Insights } = load("route.js", "engine.js", "insights.js");
  const at = (y, m, d) => +new Date(y, m - 1, d, 9);
  const trip = (id, ms, miles, gal, price = 3) => ({ r: { id, startedWallMs: ms }, e: { miles, fuelMiles: miles, gal, galTrip: gal, mpg: miles / gal, coverage: 1 }, gas: price ? { price } : null });
  // 2026-11-02 is a Monday and 11-04 the Wednesday after; 10-20 is two weeks before.
  const tr = Insights.trend([trip("a", at(2026, 10, 20), 30, 1), trip("b", at(2026, 11, 2), 20, 0.5), trip("c", at(2026, 11, 4), 20, 1), trip("d", at(2026, 11, 4), 1, 0.1, null)]);
  assert.equal(tr.weeks.length, 3); // the empty week between is there too
  assert.equal(tr.weeks.map((w) => w.trips).join(), "1,0,3");
  assert.equal(tr.weeks[1].mpg, null);
  assert.ok(Math.abs(tr.weeks[2].mpg - 41 / 1.6) < 1e-9); // miles over gallons, not an average of mpgs
  assert.equal(tr.weeks[2].cost, null); // one trip has no gas price
  assert.equal(tr.weeks[0].cost, 3);
  assert.equal(tr.months.map((m) => m.trips).join(), "1,3");
  assert.equal(tr.ranked.map((x) => x.r.id).join(), "b,a,c"); // the 1-mile hop isn't ranked
  const figures = new Map([["b", { score: 100, gal: 0.5 }], ["c", { score: 70, gal: 1 }], ["d", null]]);
  assert.equal(Insights.weekScore(tr.weeks[2].ids, figures), 80);
  assert.equal(Insights.weekScore(tr.weeks[0].ids, figures), null);
});

// The same cases are checked by the server's and the phone's tests: a rule changed in one copy only fails here or there.
test("the rules the phone and the server have copies of give the shared answers", () => {
  const cases = JSON.parse(readFileSync(new URL("../../shared/cases.json", import.meta.url), "utf8"));
  const { Gas } = load("route.js", "engine.js");
  for (const [lat, lon, region] of cases.gasRegion) assert.equal(Gas.region(lat, lon), region, `${lat}, ${lon}`);
  for (const [a, b, c, d, m] of cases.haversine) assert.ok(Math.abs(Route.haversine(a, b, c, d) - m) < 0.01, `${a}, ${b}`);
  for (const c of cases.segmentMeters) assert.equal(Route.segmentMeters(...c.slice(0, 6)), c[6], JSON.stringify(c));
  for (const [v, gs] of cases.fuelGs) {
    const row = { t: 0, ...(v.fuel_rate != null ? { fuelRateLph: v.fuel_rate } : {}), ...(v.maf != null ? { maf: v.maf } : {}), ...(v.commanded_lambda != null ? { lambda: v.commanded_lambda } : {}) };
    const got = Engine.derive([row])[0].fuelGs;
    if (gs == null) assert.equal(got, null); else assert.ok(Math.abs(got - gs) < 1e-6, JSON.stringify(v));
  }
});

test("small amounts of gas read in ounces, larger ones in gallons", () => {
  const { gasAmount } = load("route.js", "engine.js");
  assert.equal(gasAmount(0.05), "6.4 oz");
  assert.equal(gasAmount(0.15), "19 oz");
  assert.equal(gasAmount(0.001), "0.1 oz");
  assert.equal(gasAmount(0.0002), "<0.1 oz");
  assert.equal(gasAmount(0), "0 oz");
  assert.equal(gasAmount(0.25), "0.25 gal");
  assert.equal(gasAmount(1.234), "1.23 gal");
  assert.equal(gasAmount(12.34), "12.3 gal");
  assert.equal(gasAmount(-0.02), "-2.6 oz");
  assert.equal(gasAmount(null), "–");
});

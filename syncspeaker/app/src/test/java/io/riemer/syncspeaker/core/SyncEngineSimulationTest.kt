package io.riemer.syncspeaker.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.random.Random

/**
 * Simuliert ein Android-Audiosystem in virtueller Zeit und prüft, ob die [SyncEngine] den
 * Titel zur richtigen (Host-)Zeit am Lautsprecher ausgibt.
 *
 * Nachgebildet werden: blockierendes write() mit 200-ms-Puffer, ein Mixer, der alle 10 ms einen
 * Block abholt, die Verzögerung bis zum Ausgang, ein falsch gehender Audio-Quarz, eine driftende
 * Systemuhr, verrauschte Zeitstempel, eine vom System nicht gemeldete Zusatzlatenz und Aussetzer.
 */
class SyncEngineSimulationTest {

    private class SimOutput(
        private val random: Random,
        override val sampleRate: Int = 48000,
        private val bufferFrames: Int = 9600,
        private val halLatencyNs: Long = 37_000_000L,
        private val audioClockPpm: Double = -120.0,  // Audio-Quarz gegenüber echter Zeit
        private val localClockPpm: Double = 45.0,    // System.nanoTime gegenüber Host-Uhr
        private val localOffsetNs: Long = 987_654_321_000L,
        private val tsNoiseNs: Double = 50_000.0,
        private val periodNs: Long = 10_000_000L,
        val hiddenLatencyNs: Long = 0L,
    ) : AudioOutput {
        /** echte Zeit = Host-Zeit (ns) */
        var trueNs = 1_000_000_000L
            private set
        private var nextBoundaryNs = trueNs + periodNs
        private var consumed = 0.0
        private var written = 0L
        private var rateHz = sampleRate.toDouble()
        private var pendingRateHz = rateHz
        private var underruns = 0

        // Mixer-Perioden: Startzeit, Frames [c0, c1), tatsächliche Frames pro Sekunde
        private val pStart = ArrayList<Long>()
        private val pC0 = ArrayList<Double>()
        private val pC1 = ArrayList<Double>()
        private val pRate = ArrayList<Double>()

        /** geschriebene Blöcke: (Ausgabe-Frame, Song-Frame) des ersten hörbaren Frames */
        val chunks = ArrayList<LongArray>()

        fun localNow(): Long = toLocal(trueNs)
        fun toLocal(t: Long): Long = localOffsetNs + Math.round(t * (1 + localClockPpm * 1e-6))
        fun toTrue(local: Long): Long = Math.round((local - localOffsetNs) / (1 + localClockPpm * 1e-6))

        /** Zeit vergehen lassen, ohne zu schreiben (z. B. App hängt kurz) */
        fun stall(ns: Long) = advanceTo(trueNs + ns)

        private fun advanceTo(t: Long) {
            while (nextBoundaryNs <= t) {
                rateHz = pendingRateHz
                val actual = rateHz * (1 + audioClockPpm * 1e-6)
                val want = actual * periodNs / 1e9
                val c0 = consumed
                if (written - consumed < want) {
                    underruns++
                    consumed = written.toDouble()
                } else {
                    consumed += want
                }
                pStart.add(nextBoundaryNs)
                pC0.add(c0)
                pC1.add(consumed)
                pRate.add(actual)
                nextBoundaryNs += periodNs
            }
            if (t > trueNs) trueNs = t
        }

        override fun write(buf: ShortArray, frames: Int): Int {
            while (written + frames - consumed > bufferFrames) advanceTo(nextBoundaryNs)
            for (i in 0 until frames) {
                val l = buf[2 * i].toInt()
                if (l != 0) {
                    chunks.add(longArrayOf(written + i, decode(l, buf[2 * i + 1].toInt())))
                    break
                }
            }
            written += frames
            advanceTo(trueNs + 20_000L)
            return frames
        }

        override fun getTimestamp(out: FrameTime): Boolean {
            val limit = trueNs - halLatencyNs
            var k = pStart.size - 1
            while (k >= 0 && (pStart[k] > limit || pC1[k] - pC0[k] < 1.0)) k--
            if (k < 0) return false
            val f = ceil(pC0[k]).toLong()
            val t = pStart[k] + (f - pC0[k]) / pRate[k] * 1e9 + halLatencyNs
            out.frame = f
            out.timeNs = toLocal(Math.round(t)) + Math.round(random.nextGaussian() * tsNoiseNs)
            return true
        }

        override fun setPlaybackRate(hz: Int) {
            pendingRateHz = hz.toDouble()
        }

        override fun underrunCount() = underruns

        /** Echte Zeit, zu der Ausgabe-Frame [n] aus dem Lautsprecher kommt; null, falls noch nicht gemischt. */
        fun soundTimeNs(n: Long): Double? {
            if (pStart.isEmpty() || n >= pC1[pC1.size - 1]) return null
            var lo = 0
            var hi = pStart.size - 1
            while (lo < hi) { // letzte Periode mit c0 <= n
                val mid = (lo + hi + 1) / 2
                if (pC0[mid] <= n) lo = mid else hi = mid - 1
            }
            return pStart[lo] + (n - pC0[lo]) / pRate[lo] * 1e9 + halLatencyNs + hiddenLatencyNs
        }
    }

    private class Network(private val random: Random, private val sim: SimOutput, private val est: ClockEstimator) {
        private val pending = ArrayList<LongArray>()
        private var nextPingNs = 0L
        private var count = 0

        private fun delayNs(): Long {
            var d = 1_500_000.0 - ln(1 - random.nextDouble()) * 3_000_000.0
            if (random.nextDouble() < 0.05) d += 50_000_000.0 + random.nextDouble() * 100_000_000.0
            return d.toLong()
        }

        fun poll() {
            val now = sim.trueNs
            if (now >= nextPingNs) {
                val d1 = delayNs()
                val d2 = delayNs()
                val t1 = now + d1
                val t2 = t1 + 50_000L
                val done = t2 + d2
                pending.add(longArrayOf(sim.toLocal(now), t1, t2, sim.toLocal(done), done))
                count++
                nextPingNs = now + 100_000_000L
            }
            val it = pending.iterator()
            while (it.hasNext()) {
                val p = it.next()
                if (p[4] <= now) {
                    est.addMeasurement(p[0], p[1], p[2], p[3])
                    it.remove()
                }
            }
        }
    }

    private class Result(val errorsMs: List<DoubleArray>, val engine: SyncEngine, val sim: SimOutput) {
        /** größter Betrag des Fehlers im Zeitfenster [fromSec, toSec] (Host-Zeit seit Start) */
        fun maxAbsErrorMs(fromSec: Double, toSec: Double = Double.MAX_VALUE): Double {
            var m = 0.0
            var n = 0
            for (e in errorsMs) if (e[0] in fromSec..toSec) {
                m = maxOf(m, abs(e[1]))
                n++
            }
            assertTrue("keine Messpunkte zwischen $fromSec und $toSec s", n > 10)
            return m
        }

        fun meanErrorMs(fromSec: Double): Double {
            val sel = errorsMs.filter { it[0] >= fromSec }
            return sel.sumOf { it[1] } / sel.size
        }

        /** Fehlerverlauf in 5-s-Abschnitten, für Fehlermeldungen */
        fun profile(): String {
            val sb = StringBuilder()
            val end = errorsMs.maxOf { it[0] }
            var from = 0.0
            while (from < end) {
                val sel = errorsMs.filter { it[0] >= from && it[0] < from + 5 }
                if (sel.isNotEmpty()) {
                    sb.append(String.format(java.util.Locale.ROOT, "\n  %4.0f–%-4.0f s: Mittel %+.3f ms, max |%.3f| ms",
                        from, from + 5, sel.sumOf { it[1] } / sel.size, sel.maxOf { abs(it[1]) }))
                }
                from += 5
            }
            return sb.append("\n  Sprünge ${engine.stats.jumps}, Aussetzer ${engine.stats.underruns}").toString()
        }

        fun check(fromSec: Double, limitMs: Double, toSec: Double = Double.MAX_VALUE) {
            val e = maxAbsErrorMs(fromSec, toSec)
            assertTrue("Fehler $e ms ab $fromSec s:" + profile(), e < limitMs)
        }
    }

    private fun song(seconds: Int): PcmSource {
        val frames = 48000 * seconds
        val pcm = ShortArray(frames * 2)
        for (i in 0 until frames) {
            pcm[2 * i] = (1 + i % 32767).toShort()
            pcm[2 * i + 1] = (i / 32767).toShort()
        }
        return PcmSource.complete("test", "Test", pcm)
    }

    private fun run(
        seed: Int = 1,
        seconds: Double = 40.0,
        startOffsetSec: Double = 1.0,
        perfectClock: Boolean = true,
        hiddenLatencyNs: Long = 0L,
        extraLatencyNs: Long = 0L,
        stallAtSec: Double = -1.0,
        stallNs: Long = 0L,
        audioClockPpm: Double = -120.0,
        localClockPpm: Double = 45.0,
    ): Result {
        val random = Random(seed)
        val sim = SimOutput(random, hiddenLatencyNs = hiddenLatencyNs, audioClockPpm = audioClockPpm, localClockPpm = localClockPpm)
        val est = ClockEstimator()
        val net = Network(random, sim, est)
        val hostClock = if (perfectClock) {
            HostClock { sim.toTrue(it) }
        } else {
            HostClock { est.model?.toHost(it) }
        }
        val engine = SyncEngine(sim, { sim.localNow() }, hostClock, fadeFrames = 0)
        engine.extraLatencyNs = extraLatencyNs
        val src = song(120)
        val t0 = sim.trueNs
        val start = t0 + (startOffsetSec * 1e9).toLong()
        engine.play(src, start)
        val end = t0 + (seconds * 1e9).toLong()
        var stalled = stallAtSec < 0
        while (sim.trueNs < end) {
            net.poll()
            engine.step()
            if (!stalled && sim.trueNs >= t0 + stallAtSec * 1e9) {
                sim.stall(stallNs)
                stalled = true
            }
        }
        val errors = ArrayList<DoubleArray>()
        for (c in sim.chunks) {
            val heard = sim.soundTimeNs(c[0]) ?: continue
            val ideal = start + c[1] * 1e9 / 48000
            errors.add(doubleArrayOf((heard - t0) / 1e9, (heard - ideal) / 1e6))
        }
        return Result(errors, engine, sim)
    }

    @Test
    fun perfectClockConvergesBelowQuarterMillisecond() {
        val r = run()
        r.check(3.0, 0.25)
        r.check(20.0, 0.1)
        assertEquals(0, r.engine.stats.jumps)
        assertEquals("spielt", r.engine.stats.state)
    }

    @Test
    fun startsExactlyAtStartTime() {
        val r = run(seconds = 5.0, startOffsetSec = 2.0)
        val first = r.errorsMs.minByOrNull { it[0] }!!
        // erstes hörbares Frame bei ~2 s und am richtigen Platz
        assertEquals(2.0, first[0], 0.01)
        assertTrue("Fehler ${first[1]} ms", abs(first[1]) < 0.3)
    }

    @Test
    fun estimatedClockOverJitteryWifiStaysBelowHalfMillisecond() {
        for (seed in 1..5) {
            val r = run(seed = seed, seconds = 60.0, perfectClock = false)
            r.check(15.0, 0.5)
            assertEquals("Seed $seed: Sprünge", 0, r.engine.stats.jumps)
        }
    }

    @Test
    fun lateJoinerJumpsToCurrentPosition() {
        val r = run(seconds = 10.0, startOffsetSec = -20.0)
        val first = r.errorsMs.minByOrNull { it[0] }!!
        assertTrue("erster Fehler ${first[1]} ms", abs(first[1]) < 0.3)
        r.check(3.0, 0.25)
    }

    @Test
    fun hiddenLatencyShowsUpUntilCompensated() {
        val uncompensated = run(seconds = 20.0, hiddenLatencyNs = 30_000_000L)
        assertEquals(uncompensated.profile(), 30.0, uncompensated.meanErrorMs(10.0), 0.1)
        val compensated = run(seconds = 20.0, hiddenLatencyNs = 30_000_000L, extraLatencyNs = 30_000_000L)
        compensated.check(5.0, 0.25)
    }

    @Test
    fun recoversAfterUnderrun() {
        val r = run(seconds = 20.0, stallAtSec = 8.0, stallNs = 300_000_000L)
        assertTrue("kein Aussetzer simuliert", r.engine.stats.underruns > 0)
        r.check(3.0, 0.25, toSec = 7.9)
        r.check(10.0, 0.25)
    }

    @Test
    fun handlesStrongClockErrors() {
        // ±300 ppm sind deutlich mehr, als Geräte üblicherweise abweichen (≈ ±50 ppm)
        val r = run(seconds = 40.0, audioClockPpm = 300.0, localClockPpm = -200.0)
        r.check(25.0, 0.25)
    }

    private companion object {
        fun decode(l: Int, r: Int): Long = (l - 1).toLong() + r.toLong() * 32767
    }
}

private fun Random.nextGaussian(): Double {
    // Box-Muller
    val u1 = 1.0 - nextDouble()
    val u2 = nextDouble()
    return kotlin.math.sqrt(-2.0 * ln(u1)) * kotlin.math.cos(2 * Math.PI * u2)
}

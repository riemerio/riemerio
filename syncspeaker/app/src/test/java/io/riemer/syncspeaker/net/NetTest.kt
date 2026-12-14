package io.riemer.syncspeaker.net

import io.riemer.syncspeaker.core.ClockEstimator
import io.riemer.syncspeaker.core.Generated
import io.riemer.syncspeaker.core.PcmSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.math.abs
import kotlin.random.Random

/** Echte Sockets über Loopback: Rahmung, Titelübertragung und Uhrenabgleich. */
class NetTest {

    private fun connectedPair(): Pair<Conn, Conn> {
        ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
            val client = Socket(InetAddress.getLoopbackAddress(), server.localPort)
            return Conn(server.accept()) to Conn(client)
        }
    }

    /** Empfängt wie der Client einen Titel; liefert ihn nach TRACK_END. */
    private fun receiveTrack(conn: Conn): Pair<PcmSource, Int> {
        var src: PcmSource? = null
        var dataMessages = 0
        while (true) {
            val m = conn.receive()
            when (m.type) {
                Msg.TRACK_BEGIN -> {
                    val j = m.json()
                    val gen = j.optString("gen", "")
                    src = if (gen.isNotEmpty()) {
                        Generated.create(gen)
                    } else {
                        val frames = j.getInt("frames")
                        PcmSource(j.getString("id"), j.getString("title"), ShortArray(frames * 2), frames)
                    }
                }
                Msg.TRACK_DATA -> {
                    receiveTrackData(src!!, m.payload)
                    dataMessages++
                }
                Msg.TRACK_END -> return src!! to dataMessages
            }
        }
    }

    @Test
    fun trackArrivesBitExact() {
        val (a, b) = connectedPair()
        val r = Random(3)
        val frames = 100_000 // mehrere Blöcke, letzter unvollständig
        val pcm = ShortArray(frames * 2) { (r.nextInt(65536) - 32768).toShort() }
        val src = PcmSource.complete("abc", "Titel äöü", pcm)
        val progress = ArrayList<Float>()
        val sender = Thread { sendTrack(a, src, { true }) { progress.add(it) } }
        sender.start()
        val (got, messages) = receiveTrack(b)
        sender.join()
        assertEquals("abc", got.id)
        assertEquals("Titel äöü", got.title)
        assertEquals(frames, got.framesAvailable)
        assertTrue(got.isComplete)
        assertArrayEquals(pcm, got.pcm)
        assertEquals((frames + Msg.CHUNK_FRAMES - 1) / Msg.CHUNK_FRAMES, messages)
        assertEquals(1f, progress.last(), 0f)
        a.close()
        b.close()
    }

    @Test
    fun generatedTrackSendsOnlyHeader() {
        val (a, b) = connectedPair()
        val src = Generated.create(Generated.CAL_CLIENT)!!
        val sender = Thread { sendTrack(a, src, { true }) { } }
        sender.start()
        val (got, messages) = receiveTrack(b)
        sender.join()
        assertEquals(0, messages)
        assertEquals(Generated.CAL_CLIENT, got.id)
        assertArrayEquals(src.pcm, got.pcm)
        a.close()
        b.close()
    }

    @Test
    fun jsonMessagesRoundTrip() {
        val (a, b) = connectedPair()
        a.sendJson(Msg.PLAY, playJson("xyz", 1234567890123L))
        val m = b.receive()
        assertEquals(Msg.PLAY, m.type)
        assertEquals("xyz", m.json().getString("id"))
        assertEquals(1234567890123L, m.json().getLong("start"))
        a.close()
        b.close()
    }

    @Test
    fun clockSyncOverLoopback() {
        val server = TimeServer(0)
        val est = ClockEstimator()
        val client = TimeSyncClient(InetAddress.getLoopbackAddress(), server.port, est)
        try {
            val deadline = System.nanoTime() + 5_000_000_000L
            while (est.model == null || est.model!!.sampleCount < 15) {
                assertTrue("kein Uhrenabgleich zustande gekommen", System.nanoTime() < deadline)
                Thread.sleep(50)
            }
            val m = est.model
            assertNotNull(m)
            // gleiche Uhr auf beiden Seiten: Versatz muss nahe 0 sein
            val now = System.nanoTime()
            val err = m!!.toHost(now) - now
            assertTrue("Versatz ${err / 1e6} ms", abs(err) < 500_000)
            assertTrue("RTT ${m.minRttNs / 1e6} ms", m.minRttNs < 5_000_000)
            assertTrue(client.lastReplyNs > 0)
        } finally {
            client.close()
            server.close()
        }
    }
}

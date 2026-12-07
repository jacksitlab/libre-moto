/* LibreMoto companion app.
 * Copyright (C) 2026 jacksitlab. GPLv3.
 *
 * Byte-level tests of the Beeline wire format. The fixtures are the REAL
 * bytes the official app 4.2.8704 sent to a Moto II (FW 4.3.996) during the
 * 2026-12-05 ride capture — the encoder must reproduce them exactly.
 */
package de.jacksitlab.libremoto.beeline

import de.jacksitlab.libremoto.protocol.beeline.*
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BeelineProtoTest {

    private fun hex(s: String): ByteArray =
        s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    @Test
    fun `varint encodes small and large values`() {
        assertArrayEquals(hex("00"), pbVarint(0))
        assertArrayEquals(hex("01"), pbVarint(1))
        assertArrayEquals(hex("e401"), pbVarint(228))
        assertArrayEquals(hex("96 01".replace(" ", "")), pbVarint(150))
    }

    @Test
    fun `zigzag matches protobuf`() {
        // encode direction: v → 2v for v >= 0, −2v−1 for v < 0
        assertEquals(0, zigzag(0))
        assertEquals(1, zigzag(-1))
        assertEquals(2, zigzag(1))
        assertEquals(3, zigzag(-2))
        assertEquals(4, zigzag(2))
    }

    @Test
    fun `Map proto is byte-identical to the official app`() {
        // Real block (capture t=5926.59, reference_id 95):
        // 08 5f 18 0a 20 31 28 5a → ref=95, scale=10, offset_x=-25, offset_y=45
        assertArrayEquals(
            hex("085f180a2031285a"),
            pbMap(95, scale = 10, offsetX = -25, offsetY = 45))
    }

    @Test
    fun `negative feature types use the 10-byte sign-extended varint`() {
        // Real wire: type -54 → 08 ca ff ff ff ff ff ff ff ff 01, single point
        // (−112, 183) — the marker on the trail vertex of the real block.
        val f = pbFeature(-54, listOf(-112 to 183))
        assertArrayEquals(hex("08caffffffffffffffff011204df01ee02"), f)
    }

    @Test
    fun `r9 framing reproduces the official multi-chunk feature`() {
        // Real route-ahead feature (type 2, 9 points, 24 B proto) arrived as
        // START "1f11…" + COMPLETE "1f13…":
        val proto = hex("08021214a001bb020f20112013241124152a152a172e1730")
        val frames = framePolyline(MsgType.FEATURE, proto)
        assertEquals(
            listOf(
                "1f1108021214a001bb020f20112013241124152a",
                "1f13152a172e1730"),
            frames.map { it.toHex() })
    }

    @Test
    fun `every framed ATT value stays within the MTU-23 write`() {
        // big geometry: 60 points
        val pts = (0 until 60).map { (it * 7) % 300 - 150 to (it * 11) % 300 - 150 }
        for (p in framePolyline(MsgType.FEATURE, pbFeature(2, pts))) {
            assertTrue("ATT value ${p.size} > 20", p.size <= BeelineTransport.ATT_VALUE_MAX)
        }
    }

    @Test
    fun `END_OF_TRANSMISSION matches the capture`() {
        val frames = framePolyline(MsgType.COMMAND, PB_END_OF_TRANSMISSION)
        assertEquals("1f200801", frames[0].toHex())
    }

    @Test
    fun `simple commands are big-endian`() {
        assertArrayEquals(hex("0800000059"), cmdSetDistance(89))          // SET_DISTANCE 89 m
        assertArrayEquals(hex("250000056d"), cmdSetSpeedLimit(50))        // 50 km/h = 1389
        assertArrayEquals(hex("1c100b00"), cmdSetJunctionIndicator(0x100b))
        // 0x12 = SET_GPS_BEARING (the first cut sent 0x10 =
        // GET_CALIBRATION_OFFSET and the device ignored the bearing)
        assertArrayEquals(hex("120000000a0000021d"), cmdSetGpsBearing(0, 10, 541))
        // 0x1b = SET_ROUTE_STATUS (0x15 is SET_TOTAL_STATS)
        assertArrayEquals(hex("1b00"), cmdSetRouteStatus(0))
        // 0x23 = PLAY_BEEPS (0x2a is SET_CLIMB_STATE)
        assertArrayEquals(hex("23020a0a"), cmdPlayBeeps(2, 10, 10))
    }
}

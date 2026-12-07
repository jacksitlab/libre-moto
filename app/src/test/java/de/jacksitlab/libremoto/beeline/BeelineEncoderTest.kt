/* LibreMoto companion app.
 * Copyright (C) 2026 jacksitlab. GPLv3.
 *
 * Encoder-level tests: full blocks, cadence helpers, maneuver mapping —
 * all pure JVM (no Android types).
 */
package de.jacksitlab.libremoto.beeline

import de.jacksitlab.libremoto.protocol.Maneuver
import de.jacksitlab.libremoto.protocol.NavData
import de.jacksitlab.libremoto.protocol.NavType
import de.jacksitlab.libremoto.protocol.Point
import de.jacksitlab.libremoto.protocol.beeline.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BeelineEncoderTest {

    @Test
    fun `maneuvers map to the verified junction values`() {
        assertEquals(Junction.TURN_LEFT, BeelineEncoder.junctionOf(Maneuver.Left))
        assertEquals(Junction.TURN_RIGHT, BeelineEncoder.junctionOf(Maneuver.Right))
        assertEquals(Junction.STRAIGHT, BeelineEncoder.junctionOf(Maneuver.Straight))
        assertEquals(Junction.TURN_SLIGHT_RIGHT, BeelineEncoder.junctionOf(Maneuver.SlightRight))
        assertEquals(Junction.NO_JUNCTION, BeelineEncoder.junctionOf(null))
    }

    @Test
    fun `reference id cycles 0 to 127 then wraps to 1`() {
        var id = 0
        repeat(200) { id = BeelineEncoder.nextReferenceId(id) }
        assertEquals(73, id)   // 200 increments: 1..127, wrap to 1, ends at 73
    }

    @Test
    fun `full block is one map + features + EOT and fits the write budget`() {
        val route = listOf(Point(0, 0), Point(10, -20), Point(20, -40), Point(30, -60))
        val trail = listOf(Point(0, 0), Point(-5, 10), Point(-10, 20))
        val nav = NavData(NavType.Nav, maneuver = Maneuver.Straight, distM = 350, speedKmh = 18)
        val block = BeelineEncoder.fullBlock(nav, 155, 18, 79, 3, route, trail, playBeeps = false)

        // every write within the MTU-23 ATT value
        assertTrue(block.all { it.size <= 20 })
        // structure: nav commands … then a Map message (0x1F, type MAP single)
        val mapIdx = block.indexOfFirst { it[0] == 0x1F.toByte() && (it[1].toInt() shr 4) == MsgType.MAP }
        assertTrue("no Map message in block", mapIdx > 0)
        // the Map carries reference_id 3
        assertTrue(block[mapIdx].copyOfRange(2, 4).contentEquals(byteArrayOf(0x08, 0x03)))
        // last message is END_OF_TRANSMISSION
        assertEquals(0x1F, block.last()[0].toInt())
        assertEquals(((MsgType.COMMAND shl 4) or Tx.SINGLE), block.last()[1].toInt())
        assertTrue(block.last().copyOfRange(2, 4).contentEquals(byteArrayOf(0x08, 0x01)))
    }

    @Test
    fun `speed limit is m per s times 100 on the wire`() {
        // 1389 was the constant the official app sent on a 50 km/h road
        assertEquals(1389, kmhToWire(50))
        assertEquals(833, kmhToWire(30))
    }

    @Test
    fun `idle block switches the device home`() {
        val idle = BeelineEncoder.idleBlock()
        assertEquals(2, idle.size)
        assertEquals(Cmd.SET_PHONE_APP_STATUS, idle[0][0].toInt())
        assertEquals(Cmd.SET_SCREEN, idle[1][0].toInt())
        assertEquals(ScreenLoop.IDLE, idle[1][1].toInt())
        assertEquals(LoopScreen.HOME, idle[1][2].toInt())
    }
}

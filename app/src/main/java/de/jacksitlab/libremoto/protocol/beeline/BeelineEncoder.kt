/* LibreMoto companion app.
 * Copyright (C) 2026 jacksitlab. GPLv3.
 *
 * BeelineEncoder — turns LibreMoto's NavData / route-trail geometry into the
 * Beeline Moto II wire format. The 1 Hz block cadence mirrors the official
 * app: one nav-command burst + Map + Features + END_OF_TRANSMISSION.
 *
 * Geometry is NORTH-UP device pixels with the vehicle at the origin (the
 * device rotates the map itself via SET_GPS_BEARING). 1 wire px ≈ 0.16 m at
 * the official app's fixed scale 10 (measured: median 6.31 px/m over 1115
 * trail samples of the 2026-12-05 capture). The round viewport is ±210 px,
 * so the visible world is only ±~34 m — clip accordingly before encoding.
 */
package de.jacksitlab.libremoto.protocol.beeline

import de.jacksitlab.libremoto.protocol.Maneuver
import de.jacksitlab.libremoto.protocol.NavData
import de.jacksitlab.libremoto.protocol.NavType
import de.jacksitlab.libremoto.protocol.Point

object BeelineEncoder {

    /** OsmAnd maneuver → Beeline junction indicator. */
    fun junctionOf(maneuver: Maneuver?): Int = when (maneuver) {
        Maneuver.Left -> Junction.TURN_LEFT
        Maneuver.Right -> Junction.TURN_RIGHT
        Maneuver.SlightLeft -> Junction.TURN_SLIGHT_LEFT
        Maneuver.SlightRight -> Junction.TURN_SLIGHT_RIGHT
        Maneuver.Straight -> Junction.STRAIGHT
        Maneuver.Merge -> Junction.MERGE_LEFT
        Maneuver.UTurn -> Junction.U_TURN_LEFT
        null -> Junction.NO_JUNCTION
    }

    /** The per-second nav-command burst, in the official app's order
     *  (commands we have data for; ETA/time-remaining/progress skipped —
     *  the LibreMoto AIDL data has no arrival time or route total). */
    fun navBlock(
        nav: NavData,
        headingDeg10: Int,
        speedKmh: Int,
        phoneBattery: Int?,
        referenceId: Int,
        playBeeps: Boolean,
    ): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val rerouting = nav.type == NavType.Reroute
        out += cmdSetRouteStatus(if (rerouting) 2 else 0)
        out += cmdSetEndRideButton(0)
        nav.distM?.let { d ->
            out += cmdSetDistanceToDestination(d)
            out += cmdSetDistance(d)
        }
        nav.limitKmh?.let { out += cmdSetSpeedLimit(it) }
        out += cmdSetWaypointInfo(0, 1)
        out += cmdSetGpsBearing(headingDeg10 / 10, 10, kmhToWire(speedKmh))
        out += cmdSetMovingState(if (speedKmh >= 3) 1 else 0)
        if (playBeeps) out += cmdPlayBeeps(2, 10, 10)
        phoneBattery?.let { out += cmdSetPhoneBattery(it) }
        return out
    }

    /** The complete 1 s map-mode block: nav commands + Map + Features + EOT. */
    fun fullBlock(
        nav: NavData,
        headingDeg10: Int,
        speedKmh: Int,
        phoneBattery: Int?,
        referenceId: Int,
        route: List<Point>,
        trail: List<Point>,
        playBeeps: Boolean,
    ): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        out += navBlock(nav, headingDeg10, speedKmh, phoneBattery, referenceId, playBeeps)
        val feats = ArrayList<Pair<Int, List<Pair<Int, Int>>>>()
        route.takeIf { it.size >= 2 }?.let { feats += FeatureType.ROUTE_AHEAD to it.map { p -> p.x to p.y } }
        trail.takeIf { it.size >= 2 }?.let { feats += FeatureType.TRAIL_BEHIND to it.map { p -> p.x to p.y } }
        out += frameMapBlock(referenceId, feats)
        return out
    }

    /** Idle transition: leave the map screen, release the riding state. */
    fun idleBlock(): List<ByteArray> = listOf(
        cmdSetPhoneAppStatus(0),
        cmdSetScreen(ScreenLoop.IDLE, LoopScreen.HOME),
    )

    /** Connect handshake + setup, mirroring the official app's reconnect:
     *  identity queries (replies arrive as RX notifications) then app
     *  status/riding state. */
    fun handshake(phoneBattery: Int?): List<ByteArray> = listOf(
        cmdSimple(Cmd.GET_FIRMWARE_VERSION),
        cmdSimple(Cmd.GET_HARDWARE_VERSION),
        cmdSimple(Cmd.GET_DEVICE_UNIQUE_IDENTIFIER),
        cmdSimple(Cmd.GET_CHARGE_STATUS),
        // 0 = FOREGROUND_OR_RIDING (official app sends 0 216x, home + ride;
        // 1 = BACKGROUND and made the display sleep!)
        cmdSetPhoneAppStatus(0),
    ) + (phoneBattery?.let { listOf(cmdSetPhoneBattery(it)) } ?: emptyList())

    fun enterMapScreen(): List<ByteArray> = listOf(
        cmdSetScreen(ScreenLoop.MAP_NAVIGATION, LoopScreen.MAP_NAVIGATION),
        cmdSetRouteStatus(0),
        cmdSetEndRideButton(0),
    )

    /** Reference id counter: 0..127 then wrap (the official app's cadence). */
    fun nextReferenceId(current: Int): Int = if (current >= 127) 1 else current + 1
}

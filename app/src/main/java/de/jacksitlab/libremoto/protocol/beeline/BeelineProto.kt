/* LibreMoto companion app.
 * Copyright (C) 2026 jacksitlab. GPLv3.
 *
 * BeelineProto — wire primitives for the Beeline Moto II BLE protocol.
 *
 * Everything here was verified against a live HCI capture of the official
 * app 4.2.8704 driving firmware 4.3.996 (2026-12-05) and byte-replayed on a
 * real device (see /opt/data/beeline-analysis/ANALYSIS.md):
 *  - Transport: DEFAULT MTU 23 (the official app never negotiates); one
 *    ATT Write-Without-Response carries at most 20 bytes:
 *    [SET_POLYLINE 0x1F][r9 header][protobuf chunk <= 18 B].
 *  - r9 header = (msgType << 4) | transmission: types 0=MAP 1=FEATURE
 *    2=COMMAND; transmission 0=single, 1=start, 2=cont, 3=complete.
 *  - Map{1: reference_id varint, 3: scale varint, 4/5: offset sint32 zigzag}.
 *  - Feature{1: type int32 varint (negative types = 10-byte varint),
 *    2: geometry packed sint32 zigzag deltas}.
 *  - Command{1: type}; END_OF_TRANSMISSION = 1 terminates each map block.
 *  - Simple nav commands: big-endian, [opcode][payload] raw on TX.
 *  - Scale 10 is what the official app sends constantly; geometry units are
 *    device pixels, ~6.25 px per metre (measured from the capture's trail).
 */
package de.jacksitlab.libremoto.protocol.beeline

/** Protobuf field keys of the Map message (co.beeline.proto.Map). */
object MapField {
    const val REFERENCE_ID = 1
    const val REQUEST_ID = 2
    const val SCALE = 3
    const val OFFSET_X = 4
    const val OFFSET_Y = 5
}

/** Protobuf field keys of the Feature message (co.beeline.proto.Feature). */
object FeatureField {
    const val TYPE = 1
    const val GEOMETRY = 2
}

/** r9 message types inside SET_POLYLINE (nx7 = r9.b). */
object MsgType {
    const val MAP = 0
    const val FEATURE = 1
    const val COMMAND = 2
}

/** r9 transmission types. */
object Tx {
    const val SINGLE = 0
    const val START = 1
    const val CONT = 2
    const val COMPLETE = 3
}

/** Feature type ids as rendered by the Moto II firmware (live-verified). */
object FeatureType {
    const val TRAIL_BEHIND = 1        // chained polyline, drawn behind us
    const val ROUTE_AHEAD = 2         // chained polyline, white
    const val WATER_SEGMENT = 3       // 2-point segment pairs (river banks)
    fun road(rank: Int) = 101 + rank  // renders as rank-digit shields only
    const val DESTINATION = -55       // destination symbol
    const val WARNING = -49           // red "angry smiley"
    const val POI_GOOD = -52          // green happy smiley
}

/** Beeline command opcodes (44-command enum, big-endian payloads). */
object Cmd {
    const val GET_FIRMWARE_VERSION = 0x01
    const val GET_HARDWARE_VERSION = 0x02
    const val GET_DEVICE_UNIQUE_IDENTIFIER = 0x03
    const val GET_CHARGE_STATUS = 0x04 // 0x05 is REBOOT!
    // Values below are verified against the official app's BLE capture
    // (btsnoop, FW 4.3.996) and the community protocol enum — the first
    // cut of this object had drifted (SET_GPS_BEARING 0x10, SET_ROUTE_STATUS
    // 0x15, PLAY_BEEPS 0x2A, GET_CHARGE_STATUS 0x05=REBOOT!) and the device
    // silently ignored every one of them.
    const val SET_GPS_BEARING = 0x12
    const val SET_ROUTE_STATUS = 0x1B
    const val SET_PHONE_BATTERY_LEVEL = 0x0C
    const val SET_PHONE_APP_STATUS = 0x28
    const val SET_SCREEN = 0x0D
    const val SET_TOTAL_STATS = 0x14
    const val SET_DISTANCE = 0x08
    const val SET_BEARING = 0x09
    const val SET_SPEED = 0x0A
    const val SET_SPEED_LIMIT = 0x25
    const val SET_MOVING_STATE = 0x24
    const val SET_JUNCTION_INDICATOR = 0x1C
    const val SET_DISTANCE_TO_DESTINATION = 0x1E
    const val SET_WAYPOINT_INFO = 0x13
    const val SET_ETA = 0x21
    const val SET_TIME_REMAINING = 0x22
    const val SET_ROUTE_PROGRESS = 0x1A
    const val SET_END_RIDE_BUTTON = 0x20
    const val PLAY_BEEPS = 0x23 // 0x2A is SET_CLIMB_STATE
    const val SET_POLYLINE = 0x1F
}

/** Screen-loop ids for SET_SCREEN (V3 format: [SET_SCREEN][loop][screen]). */
object ScreenLoop {
    const val IDLE = 1
    const val ARROW_NAVIGATION = 4
    const val MAP_NAVIGATION = 5
}

object LoopScreen {
    const val HOME = 1
    const val ARROW_NAVIGATION = 5
    const val MAP_NAVIGATION = 6
}

/** Junction indicator values seen in the enum (x9.b); subset we emit. */
object Junction {
    const val NO_JUNCTION = 0
    const val TURN_LEFT = 4107
    const val TURN_RIGHT = 4108
    const val TURN_SLIGHT_LEFT = 4111
    const val TURN_SLIGHT_RIGHT = 4112
    const val STRAIGHT = 4113
    const val MERGE_LEFT = 4114
    const val U_TURN_LEFT = 4136
}

/** Transport constants. The official app keeps the DEFAULT MTU 23 — an ATT
 *  value is at most 20 bytes; 1 opcode + 1 r9 header + 18 proto bytes. */
object BeelineTransport {
    const val ATT_VALUE_MAX = 20
    const val CHUNK = 18
    /** Measured device scale at the official app's fixed scale=10. */
    const val PX_PER_METRE = 6.25
    /** Round viewport radius (~412 px display) + small margin. */
    const val VIEWPORT_RADIUS_PX = 210
}

// ---------------------------------------------------------------- protobuf

fun pbVarint(v: Int): ByteArray {
    var x = v.toLong() and 0xFFFFFFFFL
    val out = java.io.ByteArrayOutputStream(5)
    while (true) {
        if (x and 0x7FL.inv() == 0L) {
            out.write(x.toInt())
            return out.toByteArray()
        }
        out.write(((x and 0x7F) or 0x80).toInt())
        x = x ushr 7
    }
}

fun pbVarint64(v: Long): ByteArray {
    var x = v
    val out = java.io.ByteArrayOutputStream(10)
    while (true) {
        if (x and 0x7FL.inv() == 0L) {
            out.write(x.toInt())
            return out.toByteArray()
        }
        out.write(((x and 0x7F) or 0x80).toInt())
        x = x ushr 7
    }
}

/** sint32 zigzag encoding (protobuf). */
fun zigzag(v: Int): Int = (v shl 1) xor (v shr 31)

private fun pbKey(field: Int, wireType: Int) = pbVarint((field shl 3) or wireType)

fun pbVarintField(field: Int, value: Int) = pbKey(field, 0) + pbVarint(value)

/** int32 field: negative values are sign-extended to 64 bit (10-byte varint) —
 *  this is exactly how the official app encodes the negative feature types. */
fun pbInt32Field(field: Int, value: Int) =
    pbKey(field, 0) + if (value < 0) pbVarint64(value.toLong()) else pbVarint(value)

fun pbBytesField(field: Int, data: ByteArray) =
    pbKey(field, 2) + pbVarint(data.size) + data

/** Map message: reference_id (u32), fixed scale 10, viewport offsets (sint32). */
fun pbMap(referenceId: Int, scale: Int = 10, offsetX: Int = 0, offsetY: Int = 0): ByteArray {
    var out = pbVarintField(MapField.REFERENCE_ID, referenceId)
    out += pbVarintField(MapField.SCALE, scale)
    out += pbVarintField(MapField.OFFSET_X, zigzag(offsetX))
    out += pbVarintField(MapField.OFFSET_Y, zigzag(offsetY))
    return out
}

/** Feature message: type + packed zigzag delta geometry. Points are chained
 *  (first point absolute, rest deltas) — the firmware's polyline encoding. */
fun pbFeature(type: Int, points: List<Pair<Int, Int>>): ByteArray {
    val geo = java.io.ByteArrayOutputStream()
    var px = 0
    var py = 0
    for ((x, y) in points) {
        geo.write(pbVarint(zigzag(x - px)))
        geo.write(pbVarint(zigzag(y - py)))
        px = x
        py = y
    }
    return pbInt32Field(FeatureField.TYPE, type) + pbBytesField(FeatureField.GEOMETRY, geo.toByteArray())
}

/** Command{type: END_OF_TRANSMISSION} — terminates every map block. */
val PB_END_OF_TRANSMISSION: ByteArray = pbVarintField(1, 1)

/** Frame one protobuf message into ATT write payloads (20 B each):
 *  single-chunk messages carry transmission=SINGLE, longer ones use
 *  START/CONT/COMPLETE. */
fun framePolyline(msgType: Int, proto: ByteArray): List<ByteArray> {
    val chunks = proto.toList().chunked(BeelineTransport.CHUNK)
    return if (chunks.size == 1) {
        listOf(byteArrayOf(Cmd.SET_POLYLINE.toByte(), ((msgType shl 4) or Tx.SINGLE).toByte()) + chunks[0].toByteArray())
    } else {
        val out = ArrayList<ByteArray>(chunks.size)
        out.add(byteArrayOf(Cmd.SET_POLYLINE.toByte(), ((msgType shl 4) or Tx.START).toByte()) + chunks[0].toByteArray())
        for (c in chunks.subList(1, chunks.size - 1)) {
            out.add(byteArrayOf(Cmd.SET_POLYLINE.toByte(), ((msgType shl 4) or Tx.CONT).toByte()) + c.toByteArray())
        }
        out.add(byteArrayOf(Cmd.SET_POLYLINE.toByte(), ((msgType shl 4) or Tx.COMPLETE).toByte()) + chunks.last().toByteArray())
        out
    }
}

/** Frame a whole map block: Map, Features, END_OF_TRANSMISSION. */
fun frameMapBlock(referenceId: Int, features: List<Pair<Int, List<Pair<Int, Int>>>>): List<ByteArray> {
    val out = ArrayList<ByteArray>()
    out += framePolyline(MsgType.MAP, pbMap(referenceId))
    for ((type, pts) in features) {
        if (pts.size < 2 && type != FeatureType.DESTINATION && type !in setOf(FeatureType.WARNING, FeatureType.POI_GOOD)) continue
        out += framePolyline(MsgType.FEATURE, pbFeature(type, pts))
    }
    out += framePolyline(MsgType.COMMAND, PB_END_OF_TRANSMISSION)
    return out
}

// ------------------------------------------------------- simple commands

private fun be16(v: Int) = byteArrayOf(((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

private fun be32(v: Int) = byteArrayOf(
    ((v shr 24) and 0xFF).toByte(), ((v shr 16) and 0xFF).toByte(),
    ((v shr 8) and 0xFF).toByte(), (v and 0xFF).toByte())

fun cmdSimple(opcode: Int) = byteArrayOf(opcode.toByte())

fun cmdSetScreen(loop: Int, screen: Int) = byteArrayOf(Cmd.SET_SCREEN.toByte(), loop.toByte(), screen.toByte())

fun cmdSetDistance(metres: Int) = byteArrayOf(Cmd.SET_DISTANCE.toByte()) + be32(metres)

fun cmdSetBearing(degrees: Int) = byteArrayOf(Cmd.SET_BEARING.toByte()) + be16(degrees)

/** Speed fields are m/s × 100, ROUNDED (the official app sent 1389 for
 *  50 km/h — 5000/3.6 = 1388.8; truncation would drift 1 unit). */
fun kmhToWire(kmh: Int): Int = Math.round(kmh * 100 / 3.6).toInt()

fun cmdSetSpeed(kmh: Int) =
    byteArrayOf(Cmd.SET_SPEED.toByte()) + be32(kmhToWire(kmh))  // m/s × 100

/** Speed limit is m/s × 100 on the wire (1389 = 50 km/h — live-verified). */
fun cmdSetSpeedLimit(kmh: Int) =
    byteArrayOf(Cmd.SET_SPEED_LIMIT.toByte()) + be32(kmhToWire(kmh))

fun cmdSetMovingState(state: Int) = byteArrayOf(Cmd.SET_MOVING_STATE.toByte(), state.toByte())

fun cmdSetRouteStatus(status: Int) = byteArrayOf(Cmd.SET_ROUTE_STATUS.toByte(), status.toByte())

fun cmdSetEndRideButton(show: Int) = byteArrayOf(Cmd.SET_END_RIDE_BUTTON.toByte(), show.toByte())

fun cmdSetJunctionIndicator(junction: Int) =
    byteArrayOf(Cmd.SET_JUNCTION_INDICATOR.toByte()) + be16(junction) + byteArrayOf(0)

fun cmdSetDistanceToDestination(metres: Int, extra: Int = 0) =
    byteArrayOf(Cmd.SET_DISTANCE_TO_DESTINATION.toByte()) + be32(metres) + be32(extra)

fun cmdSetWaypointInfo(current: Int, total: Int) =
    byteArrayOf(Cmd.SET_WAYPOINT_INFO.toByte(), current.toByte(), total.toByte())

fun cmdSetEta(hour: Int, minute: Int) =
    byteArrayOf(Cmd.SET_ETA.toByte(), hour.toByte(), minute.toByte())

fun cmdSetTimeRemaining(hour: Int, minute: Int) =
    byteArrayOf(Cmd.SET_TIME_REMAINING.toByte(), hour.toByte(), minute.toByte())

/** Route progress, FW >= 4.3 12-bit format: current/total of the route. */
fun cmdSetRouteProgress(current: Int, total: Int) =
    byteArrayOf(Cmd.SET_ROUTE_PROGRESS.toByte()) + be16(current) + be16(total)

/** GPS bearing drives the device's map rotation. */
fun cmdSetGpsBearing(degrees: Int, accuracy: Int, speedMs100: Int) =
    byteArrayOf(Cmd.SET_GPS_BEARING.toByte()) + be16(degrees) + be16(accuracy) + be32(speedMs100)

fun cmdSetPhoneAppStatus(status: Int) =
    byteArrayOf(Cmd.SET_PHONE_APP_STATUS.toByte(), status.toByte())

fun cmdSetPhoneBattery(percent: Int) =
    byteArrayOf(Cmd.SET_PHONE_BATTERY_LEVEL.toByte(), percent.toByte())

fun cmdPlayBeeps(count: Int, onMs: Int, offMs: Int) =
    byteArrayOf(Cmd.PLAY_BEEPS.toByte(), count.toByte(), onMs.toByte(), offMs.toByte())

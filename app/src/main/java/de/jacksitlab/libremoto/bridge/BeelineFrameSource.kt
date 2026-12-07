/* LibreMoto companion app.
 * Copyright (C) 2026 jacksitlab. GPLv3.
 *
 * BeelineFrameSource — WGS84 route/trail → north-up device pixels for the
 * Beeline Moto II. Shares MapProjector's metre math with the ESP32 path;
 * only the projection differs: the Beeline wire frame is NORTH-UP
 * (x = east px, y = north px — the device rotates the map itself by the
 * SET_GPS_BEARING heading), while our ESP32 protocol uses vehicle-relative
 * screen pixels.
 */
package de.jacksitlab.libremoto.bridge

import de.jacksitlab.libremoto.protocol.Point
import de.jacksitlab.libremoto.protocol.beeline.BeelineTransport
import kotlin.math.roundToInt

object BeelineFrameSource {

    /** Visible window in metres. The device's round viewport is ±~210 px at
     *  6.25 px/m ≈ ±34 m; the official capture carries geometry out to
     *  ±~58 m, so clip a bit wider than the circle and let the device clip
     *  the pixels. */
    private const val AHEAD_M = 60.0
    private const val BEHIND_M = 30.0
    private const val SIDE_M = 60.0

    /** Cap per feature: the official app chunks streets at ≤ 64 points and
     *  keeps every proto message under 512 B — we stay far below both. */
    private const val MAX_PTS = 40

    /** Densification step in metres. OsmAnd route points are sparse in
     *  straight sections (10-100 m apart) — inside the Moto II's tiny
     *  viewport (±~34 m) the clipped route would be 2-3 points = a straight
     *  line, which is exactly what the first on-device test showed. The
     *  official app's captured route had pixel-spaced points; interpolate
     *  at ~2.5 m (≈16 px) BEFORE clipping so curves survive the window. */
    private const val DENSIFY_STEP_M = 2.5

    /** North-up device pixels: x = east px, y = +north px (NOT the ESP32
     *  screen convention, which flips north). */
    fun projectNorthUp(pts: List<LatLon>, ref: LatLon,
                       pxPerMetre: Double = BeelineTransport.PX_PER_METRE): List<Point> {
        val out = ArrayList<Point>(pts.size)
        val GUARD = 3000
        for (p in pts) {
            val (dEastM, dNorthM) = MapProjector.toMetersDelta(ref, p)
            val px = (dEastM * pxPerMetre).roundToInt().coerceIn(-GUARD, GUARD)
            val py = (dNorthM * pxPerMetre).roundToInt().coerceIn(-GUARD, GUARD)
            out.add(Point(px, py))
        }
        return out
    }

    /** Interpolate intermediate points every ~DENSIFY_STEP_M along each
     *  segment (equirectangular, like MapProjector). Sparse input stays
     *  untouched where segments are already short. */
    private fun densify(pts: List<LatLon>): List<LatLon> {
        if (pts.size < 2) return pts
        val mPerDegLat = MapProjector.METERS_PER_DEG_LAT
        val out = ArrayList<LatLon>(pts.size * 2)
        out.add(pts[0])
        for (i in 1 until pts.size) {
            val a = pts[i - 1]
            val b = pts[i]
            val mPerDegLon = mPerDegLat * kotlin.math.cos(Math.toRadians(a.latitude))
            val dN = (b.latitude - a.latitude) * mPerDegLat
            val dE = (b.longitude - a.longitude) * mPerDegLon
            val len = kotlin.math.sqrt(dN * dN + dE * dE)
            val n = (len / DENSIFY_STEP_M).toInt()
            if (n < 1) {
                out.add(b)
                continue
            }
            for (k in 1..n) {
                val f = k.toDouble() / n
                out.add(LatLon(a.latitude + dN * f / mPerDegLat,
                               a.longitude + dE * f / mPerDegLon))
            }
        }
        return out
    }

    /** Clip against the NORTH-UP window (heading 0 — the device rotates),
     *  project and decimate each visible piece. Returns one point list per
     *  clipped piece (feature-ready, vehicle-near piece first for the
     *  route input as given). */
    fun featurePieces(pts: List<LatLon>, ref: LatLon): List<List<Point>> {
        if (pts.size < 2) return emptyList()
        val pieces = MapProjector.clipPolylineToWindow(
            densify(pts), ref, 0.0, AHEAD_M, BEHIND_M, SIDE_M)
        return pieces
            .filter { it.size >= 2 }
            .map { decimate(projectNorthUp(it, ref)) }
            .filter { it.size >= 2 }
    }

    /** The vehicle-anchored piece: the piece containing the rider, with the
     *  rider position as an EXACT vertex. The device paints the polyline
     *  nearest the vehicle (within a road-width tolerance, measured 5 px
     *  white / 60 px grey) in its white "your street" style — a decimated
     *  route slice passes within ~15 px of the vehicle, which can miss the
     *  tolerance and turn the route grey (on-device symptom). The official
     *  app anchors its route exactly at the vehicle point too. */
    fun anchoredPiece(pts: List<LatLon>, ref: LatLon): List<Point>? {
        val pieces = featurePieces(pts, ref)
        if (pieces.isEmpty()) return null
        // pick the piece whose closest vertex is nearest (0,0)
        var best: List<Point>? = null
        var bestDist = Int.MAX_VALUE
        for (p in pieces) {
            val d = p.minOf { q -> kotlin.math.abs(q.x) + kotlin.math.abs(q.y) }
            if (d < bestDist) {
                bestDist = d
                best = p
            }
        }
        val piece = best ?: return null
        // insert the exact vehicle vertex (0,0): find the segment closest to
        // the origin and splice (0,0) in between
        var insertAt = 0
        var insertDist = Double.MAX_VALUE
        for (i in 0 until piece.size - 1) {
            val a = piece[i]
            val b = piece[i + 1]
            val d = pointSegDist(0.0, 0.0, a.x.toDouble(), a.y.toDouble(), b.x.toDouble(), b.y.toDouble())
            if (d < insertDist) {
                insertDist = d
                insertAt = i + 1
            }
        }
        val out = ArrayList<Point>(piece.size + 1)
        out.addAll(piece.subList(0, insertAt))
        out.add(Point(0, 0))
        out.addAll(piece.subList(insertAt, piece.size))
        return out
    }

    private fun pointSegDist(px: Double, py: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
        val dx = bx - ax
        val dy = by - ay
        val len2 = dx * dx + dy * dy
        val t = if (len2 == 0.0) 0.0 else (((px - ax) * dx + (py - ay) * dy) / len2).coerceIn(0.0, 1.0)
        val ex = ax + dx * t - px
        val ey = ay + dy * t - py
        return kotlin.math.sqrt(ex * ex + ey * ey)
    }

    /** Uniform decimation keeps first/last and spreads the rest evenly. */
    private fun decimate(pts: List<Point>): List<Point> {
        if (pts.size <= MAX_PTS) return pts
        val out = ArrayList<Point>(MAX_PTS)
        val step = (pts.size - 1).toDouble() / (MAX_PTS - 1)
        for (i in 0 until MAX_PTS) {
            out.add(pts[Math.round(i * step).toInt()])
        }
        return out
    }
}

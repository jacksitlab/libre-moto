/* LibreMoto companion app.
 * Copyright (C) 2026 jacksitlab. GPLv3.
 *
 * NavSource — the data contract that the BLE sender consumes.
 * Two implementations ship:
 *   MockNavSource   — deterministic canned route (device bring-up, no osmAnd)
 *   OsmAndNavSource — reads live nav data from OsmAnd via the official AIDL API
 * Adding a third source (Organic Maps, Navit, …) needs no BLE changes.
 */
package de.jacksitlab.libremoto.bridge

import de.jacksitlab.libremoto.protocol.MapFrame
import de.jacksitlab.libremoto.protocol.NavData

/** Raw route/trail for alternate display encoders (Beeline Moto II).
 *  Route and trail are WGS84 polylines; the trail is most-recent-first
 *  (trail[0] is the point nearest the vehicle). */
data class BeelineGeometry(
    val route: List<LatLon>,
    val trail: List<LatLon>,
    val vehicle: LatLon,
    val headingDeg10: Int,
)

interface NavSource {
    /** Human readable identity, shown in the UI + logs. */
    val label: String

    /** true while the source believes a navigation session is active. */
    val isNavigating: Boolean

    /** Refresh source data (pull route geometry, read GPS, etc.).
     *  Called by the stream timer before navData()/mapFrame() each tick.
     *  Non-blocking: may kick off async work and return stale data. */
    fun refresh() {}

    /** Current turn instruction (null when no nav active). */
    fun navData(): NavData

    /** Current vector map frame (route + nearby roads). May return a cheap
     * "route only" frame when the full window isn't ready. */
    fun mapFrame(seq: Int): MapFrame

    /** Battery % of the phone, if cheaply readable. */
    fun batteryPercent(): Int?

    /** Raw route/trail for the Beeline Moto II encoder. Null when the source
     *  has no route. Only consumed when the display type is Beeline. */
    fun beelineGeometry(): BeelineGeometry? = null

    fun start()
    fun stop()
}

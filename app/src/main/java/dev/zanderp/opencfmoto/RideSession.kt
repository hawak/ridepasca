// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RidePasca (from RideScreen AA / OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import android.content.Context
import android.os.SystemClock

/**
 * When a ride on the dash starts and ends. This is the session part of RideScreen's WearBridge, without
 * the watch: called from the AA service ticks / teardown, it tells [RideExtras] (trip, crash detector,
 * parking spot…) about every start and stop.
 */
object RideSession {
    @Volatile private var sessionActive = false
    private var reconnectingSince = 0L
    /** A short drop mid-ride (clock resync, Wi-Fi hiccup) keeps the session; a longer one ends it. */
    private const val RIDE_END_AFTER_DROP_MS = 45_000L

    fun sync(context: Context) {
        val ctx = context.applicationContext
        val phase = ConnectionState.phase
        // Switching the bike off makes the app wait for it indefinitely: the ride must still end here
        // (parking spot); before, only the Stop button ended it.
        val now = SystemClock.elapsedRealtime()
        if (phase == Phase.RECONNECTING) {
            if (reconnectingSince == 0L) reconnectingSince = now
        } else {
            reconnectingSince = 0L
        }
        val dropTooLong = phase == Phase.WAITING_FOR_BIKE ||
            (reconnectingSince > 0L && now - reconnectingSince > RIDE_END_AFTER_DROP_MS)
        // While the dash link is up, remember where the bike is: the ride is only declared over
        // 45 s after the link drops, and by then the rider has walked away from the bike.
        if (phase == Phase.STREAMING) try { Parking.noteWhileLinked(ctx) } catch (_: Exception) {}
        val active = phase == Phase.STREAMING || (sessionActive && phase.busy && !dropTooLong)
        if (active == sessionActive) return
        sessionActive = active
        LogBus.log("[RIDE] session ${if (active) "start" else "stop"}")
        RideExtras.onSession(ctx, active)
    }
}

// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import android.net.Network
import java.net.Inet4Address

/**
 * Process-global handle to the bike PXC client ([EasyConnProber]).
 *
 * Held here — not only as a [MainActivity] field — so the Android Auto → bike hand-off and the
 * Stop control survive a [MainActivity] recreation. Triggering Google Android Auto (self-mode)
 * brings Gearhead to the foreground, which can destroy and recreate [MainActivity] while the AA
 * receiver keeps running in [AndroidAutoService]. The bike connection must not be torn down or
 * orphaned when that happens: a fresh activity re-reads the SAME prober instance from here instead
 * of constructing a new one that would leave the running one leaked and unstoppable.
 *
 * Matches the existing process-global style ([AaVideoBridge], [ProjectionHolder], [BikeProfileHolder]).
 */
object BikeLink {
    @Volatile var prober: EasyConnProber? = null
    @Volatile private var appContext: Context? = null

    // ---- Android Auto → bike start coordination (parallel-startup gate) ----
    // The two slow steps used to be serial: wait for AA "steady video", THEN pop the Wi-Fi join
    // dialog, THEN probe the bike. We now kick off the Wi-Fi join IN PARALLEL with AA boot and only
    // start the probe once BOTH are ready — the user accepts the Wi-Fi dialog while AA is still
    // spinning up, shaving several seconds. The bike still never gets probed before AA has frames to
    // serve, so streaming correctness is unchanged. Lives here so a MainActivity recreation
    // mid-startup doesn't lose the pending gate.
    @Volatile private var aaVideoSteady = false
    /** Android Auto video has gone steady in this connect (read by the prober's hang-up diagnosis). */
    fun isAaVideoSteady(): Boolean = aaVideoSteady
    /**
     * The bike is linked through the phone's own Wi-Fi (hotspot join, not Wi-Fi Direct): that radio
     * can be on one network only, so asking for the dash cam's Wi-Fi would knock the bike off.
     */
    fun bikeOnPhoneWifi(): Boolean = networkReady && p2pBindIp == null
    /** How long ago the current Connect began (Long.MAX_VALUE if none). */
    fun connectAgeMs(): Long = if (connectStartedAt == 0L) Long.MAX_VALUE else android.os.SystemClock.elapsedRealtime() - connectStartedAt
    /** When this connect began: a Wi‑Fi blip in the first seconds is not an Android Auto failure. */
    @Volatile private var connectStartedAt = 0L
    @Volatile private var bikeNetwork: Network? = null
    @Volatile private var networkReady = false
    @Volatile private var proberStarted = false
    /** Wi‑Fi Direct path: no [Network], so the prober binds/probes with these overrides. */
    @Volatile private var p2pBindIp: Inet4Address? = null
    @Volatile private var p2pGatewayIp: Inet4Address? = null
    @Volatile private var aaDropRetried = false
    /** Re-triggers spent on drops that happen once the bike is already linked (125M, 19 Oct). */
    @Volatile private var aaLiveDropRetries = 0

    /** Reset the gate at the start of a fresh Android Auto connection attempt. */
    @Synchronized
    fun beginHandoff(context: Context? = null) {
        if (context != null) appContext = context.applicationContext
        rejoinToken++   // a fresh Connect supersedes a pending background re-join
        aaVideoSteady = false
        connectStartedAt = android.os.SystemClock.elapsedRealtime()
        bikeNetwork = null
        networkReady = false
        proberStarted = false
        p2pBindIp = null
        p2pGatewayIp = null
        aaDropRetried = false
        aaLiveDropRetries = 0
        AaVideoBridge.aaSessionSeen = false
        AaVideoBridge.husWedged = false
        // Leave the bike Network held, but unpin the process so AA can use 127.0.0.1.
        appContext?.let { BikeWifi.unbindProcess(context = it) }
    }

    /** One extra self-mode trigger after AA attaches then dies before video is steady. */
    @Synchronized
    fun takeAaDropRetry(): Boolean {
        if (aaDropRetried || aaVideoSteady) return false
        aaDropRetried = true
        return true
    }

    /**
     * Android Auto dropped *after* the bike was linked (seen on the Zontes 125M: AA went quiet a few
     * seconds after our own hotspot came up, and the dash kept showing the last frozen frame).
     * Allow a few self-mode re-triggers per connect so AA comes back on its own.
     */
    @Synchronized
    fun takeAaLiveDropRetry(): Int {
        if (!aaVideoSteady || !(proberStarted || networkReady) || aaLiveDropRetries >= 3) return 0
        aaLiveDropRetries++
        return aaLiveDropRetries
    }

    @Synchronized
    fun markAaVideoSteady() {
        aaVideoSteady = true
        maybeStartProbe()
    }

    /** [network] may be null on some devices (process already bound); readiness is the real signal. */
    @Synchronized
    fun markWifiReady(network: Network?) {
        bikeNetwork = network
        networkReady = true
        maybeStartProbe()
    }

    /** Wi‑Fi Direct: no [Network] — store bind/gateway IPs and mark ready. */
    @Synchronized
    fun markP2pReady(bindIp: Inet4Address, gatewayIp: Inet4Address) {
        p2pBindIp = bindIp
        p2pGatewayIp = gatewayIp
        bikeNetwork = null
        networkReady = true
        maybeStartProbe()
    }

    private fun maybeStartProbe() {
        if (proberStarted || !aaVideoSteady || !networkReady) return
        val p = prober ?: return
        proberStarted = true
        appContext?.let { ctx ->
            if (BikeWifi.rebindProcessToBike(ctx)) {
                LogBus.log("→ process bound to bike Wi-Fi (AA video is live)")
            }
        }
        LogBus.log("→ AA video + bike Wi-Fi both ready — starting EasyConn PXC flow …")
        ConnectionState.set(Phase.PXC_CONNECTING)
        appContext?.let { if (!SimulatorTarget.isTarget(it, p2pGatewayIp)) DashClockBle.start(it) }
        try {
            p.start(bikeNetwork, gatewayOverride = p2pGatewayIp, bindIpOverride = p2pBindIp)
        } catch (e: Exception) {
            LogBus.log("prober start failed: $e")
            ConnectionState.set(Phase.ERROR, "prober start failed")
        }
    }

    /**
     * RidePasca 0.6.5 · the bike was switched off and on (its Bluetooth is back) while Android Auto is
     * still running in the phone. Only the Voge's Wi-Fi Direct group is gone, and the prober keeps
     * knocking on an address that no longer exists. Join the group again from here — no activity, so it
     * works with the screen off — and restart the prober on the fresh addresses.
     * Returns false when this can't apply (AA parked/ended, simulator, not a Wi-Fi Direct bike): the
     * caller then does a full Stop + Connect. [onGiveUp] runs if the re-join doesn't bring the dash back.
     */
    @Volatile private var rejoinToken = 0
    /** The dash came back (STREAMING) after the last re-join: the give-up timer then has nothing to do. */
    @Volatile private var streamedSinceRejoin = false
    fun noteStreaming() { streamedSinceRejoin = true }

    fun p2pRejoin(ctx: Context, onGiveUp: () -> Unit): Boolean {
        val app = ctx.applicationContext
        val qr = BikeMemory.lastQr(app) ?: return false
        if (SimulatorTarget.target(app) != null) return false
        if (!qr.supportsP2p || !qr.ssid.startsWith("DIRECT-", ignoreCase = true)) return false
        if (AndroidAutoService.isParked || !AaVideoBridge.aaSessionLive || !aaVideoSteady) {
            LogBus.log("[REJOIN] Android Auto no longer live (parked=${AndroidAutoService.isParked}) — full Stop + Connect instead")
            return false
        }
        val p = prober ?: return false
        if (!BikeWifiP2p.hasPermission(app)) return false
        val token = ++rejoinToken
        streamedSinceRejoin = false
        appContext = app
        LogBus.log("[REJOIN] Android Auto still live — re-joining the bike's Wi-Fi Direct in the background")
        ConnectionState.set(Phase.JOINING_WIFI, "reconnecting")
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        var gaveUp = false
        val giveUp = { why: String ->
            val ph = ConnectionState.phase
            if (!gaveUp && token == rejoinToken && ph != Phase.STOPPED && ph != Phase.IDLE) {
                gaveUp = true
                LogBus.log("[REJOIN] $why — full Stop + Connect")
                main.post { onGiveUp() }
            }
        }
        BikeWifiP2p.connect(
            context = app,
            qr = qr,
            timeoutMs = 20_000L,
            onConnected = { bindIp, gatewayIp ->
                if (token != rejoinToken) return@connect
                BikeMemory.setWinningTransport(app, qr.ssid, "P2P")
                synchronized(this) {
                    LogBus.log("[REJOIN] group back: phone=${bindIp.hostAddress} bike=${gatewayIp.hostAddress} — restarting the dash link")
                    try { p.stop() } catch (_: Exception) {}
                    p2pBindIp = bindIp
                    p2pGatewayIp = gatewayIp
                    bikeNetwork = null
                    networkReady = true
                    proberStarted = true
                    BikeWifi.rebindProcessToBike(app)
                    DashClockBle.start(app)
                    ConnectionState.set(Phase.PXC_CONNECTING, "reconnecting")
                    try {
                        p.start(null, gatewayOverride = gatewayIp, bindIpOverride = bindIp)
                    } catch (e: Exception) {
                        LogBus.log("[REJOIN] prober start failed: $e")
                    }
                }
            },
            onFailed = { reason -> giveUp("Wi-Fi Direct re-join failed: $reason") },
            log = LogBus::log,
        )
        // Group formed but the dash never took the picture again → the proven path.
        main.postDelayed({
            // 22 Dec: the dash was back, then the rider switched the bike off for good — this used to
            // fire a full Stop + Connect against a switched-off bike (Wi-Fi picker "searching" hourglass).
            if (!streamedSinceRejoin && ConnectionState.phase != Phase.STREAMING) giveUp("dash not back 45 s after the re-join")
        }, 45_000L)
        return true
    }

    /**
     * The bike's Wi-Fi came back after a drop (e.g. the rider stopped and restarted the bike). The
     * old prober was probing a dead interface with stale IPs/server binds, so fully restart it on the
     * fresh [network]: stop it (this only closes sockets/servers — the shared Android Auto pipeline is
     * owned by [AndroidAutoService] and survives), then start again so it rebinds and re-probes. Called
     * by [BikeWifi] on every re-acquisition after the first.
     */
    @Synchronized
    fun onWifiReacquired(network: Network?) {
        // If the service parked Android Auto (long outage → torn down to save battery), it must rebuild
        // AA before the bike link is useful — hand off to the service instead of restarting the prober
        // against a dead (stopped) pipeline.
        if (AndroidAutoService.isParked) {
            LogBus.log("→ Wi-Fi back while AA parked — asking service to resume")
            AndroidAutoService.requestResume()
            return
        }
        val p = prober ?: return
        // No Android Auto video yet (AA failed to attach, or dropped before going steady): linking the
        // dash now gives it a black screen, it hangs up after ~10 s and we loop. Keep the fresh network
        // and let the normal gate ([markAaVideoSteady]) start the dash once AA really has frames.
        // Only for the AA flow: Map / Mirror never go through the gate (networkReady stays false there).
        // The own map has no Android Auto video to wait for: a 3-minute stop ended in "Android Auto isn't sending
        // video" and the map never came back (rc7 ride, 10 Dec).
        if (GpxSession.active) AndroidAutoService.mapBikeBack()
        if (networkReady && !aaVideoSteady && !GpxSession.active) {
            LogBus.log("→ Wi-Fi back but Android Auto has no video yet — holding the dash link until it does")
            try { p.stop() } catch (_: Exception) {}
            bikeNetwork = network
            networkReady = true
            proberStarted = false
            // Right after Connect, Android often swaps the bike network once (e.g. the watch-mode
            // request hands over to ours) before Android Auto has had time to start: that is not an
            // error, keep waiting. Only a later drop without video is worth telling the rider.
            val sinceStart = android.os.SystemClock.elapsedRealtime() - connectStartedAt
            if (connectStartedAt > 0 && sinceStart < 45_000L) {
                ConnectionState.set(Phase.STARTING_AA, "waiting for Android Auto video")
            } else {
                ConnectionState.set(Phase.ERROR, "Android Auto isn't sending video — tap Connect")
            }
            return
        }
        LogBus.log("→ restarting bike link on re-acquired Wi-Fi")
        ConnectionState.set(Phase.PXC_CONNECTING, "reconnecting")
        try { p.stop() } catch (_: Exception) {}
        bikeNetwork = network
        networkReady = true
        proberStarted = true
        appContext?.let { DashClockBle.start(it) }
        try {
            p.start(network)
        } catch (e: Exception) {
            LogBus.log("prober restart failed: $e")
            ConnectionState.set(Phase.ERROR, "prober restart failed")
        }
    }
}

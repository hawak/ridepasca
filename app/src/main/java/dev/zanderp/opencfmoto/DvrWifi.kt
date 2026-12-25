// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RidePasca (from RideScreen AA / OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.os.Handler
import android.os.Looper

/**
 * RidePasca 0.6.5 · keep the phone on the dash cam's Wi-Fi while the bike is connected.
 *
 * The DVR's Wi-Fi has no internet, so Android often leaves it (or never joins it) in favour of mobile
 * data — the rider had to switch mobile data off to get the cameras back (22 Dec 2026). Here the app
 * nudges the phone (Wi-Fi scans) until it is back on the saved dash cam network, from "Connected" to Stop.
 */
object DvrWifi {
    private const val PREFS = "dvr_wifi"
    private const val KEY_SSID = "ssid"
    private const val KEY_PWD = "pwd"
    const val DEFAULT_PWD = "12345678"
    private const val RETRY_MS = 30_000L
    private const val FAST_MS = 8_000L

    @Volatile private var app: Context? = null
    @Volatile private var wanted = false
    private val main = Handler(Looper.getMainLooper())
    private val retry = Runnable { request() }

    fun init(ctx: Context) { app = ctx.applicationContext }

    // ---- 24 Dec: the rider's switch on the Home ("Telecamere") and what the Home card shows.
    private const val KEY_ON = "on"
    enum class Status { OFF, IDLE, SEARCHING, CONNECTED }

    /** The Home card listens here (main thread). */
    @Volatile var onChange: (() -> Unit)? = null
    private fun changed() { main.post { try { onChange?.invoke() } catch (_: Exception) {} } }

    fun enabled(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, true)

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).apply()
        LogBus.log("[DVR-WIFI] cameras ${if (on) "on" else "off"} (Home switch)")
        main.post { if (on) { askAfter = 0L; if (wanted) request() } else release("cameras switched off") ; changed() }
    }

    fun status(ctx: Context): Status = when {
        !enabled(ctx) -> Status.OFF
        onDvr -> Status.CONNECTED
        !wanted -> Status.IDLE
        else -> Status.SEARCHING
    }

    /**
     * Android's Wi-Fi list as a panel over the app: opening it makes the phone scan, and the moment the
     * dash cam shows up our pending request joins it (in the field that was the only thing that always worked).
     */
    fun openWifiPanel(a: android.app.Activity) {
        LogBus.log("[DVR-WIFI] rider asked to look for the dash cam — opening Android's Wi-Fi panel")
        main.post { askAfter = 0L; if (wanted) request() }
        try {
            val i = if (android.os.Build.VERSION.SDK_INT >= 29) android.content.Intent(android.provider.Settings.Panel.ACTION_WIFI)
                else android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)
            a.startActivity(i)
        } catch (_: Exception) {
            try { a.startActivity(android.content.Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)) } catch (_: Exception) {}
        }
    }

    fun ssid(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_SSID, null)?.takeIf { it.isNotBlank() }

    fun pwd(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_PWD, null) ?: DEFAULT_PWD

    fun save(ctx: Context, ssid: String?, pwd: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_SSID, ssid?.trim()?.takeIf { it.isNotEmpty() })
            .putString(KEY_PWD, pwd)
            .apply()
        LogBus.log("[DVR-WIFI] dash cam Wi-Fi set to '${ssid ?: "-"}'")
        main.post { if (wanted) request() }
    }

    /** Called on every connection phase change. */
    fun onPhase(p: Phase) {
        when (p) {
            Phase.STREAMING -> main.post { if (!wanted) { wanted = true; changed() }; askAfter = 0L; request() }
            Phase.STOPPED, Phase.IDLE -> main.post { wanted = false; release("bike link stopped"); changed() }
            else -> {}   // bike off / reconnecting: the request stays out, Android joins the DVR when it is back
        }
    }

    /** The phone is on the DVR's subnet through [n]: remember that network's name if none is set. */
    fun learnFrom(ctx: Context, n: Network) {
        if (ssid(ctx) != null) return
        try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return
            var name = (cm.getNetworkCapabilities(n)?.transportInfo as? WifiInfo)?.ssid
            if (name.isNullOrBlank() || name.contains("unknown ssid")) {
                @Suppress("DEPRECATION")
                name = (ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo?.ssid
            }
            val clean = name?.removeSurrounding("\"")?.takeIf { it.isNotBlank() && !it.contains("unknown ssid") } ?: return
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_SSID, clean).apply()
            LogBus.log("[DVR-WIFI] learned the dash cam Wi-Fi: '$clean'")
        } catch (_: Exception) {}
    }

    /**
     * 0.6.5, 3rd try (22 Dec evening, from the phone's own Wi-Fi log): after the bike is switched off the
     * DVR's network "fails validation" (no internet) and Android puts it on a block list for 5, then 10,
     * then 20 minutes — scans don't help, only picking it by hand clears that. So:
     *  - the dash cam is in range but the phone isn't on it → ask Android for it by name, local only
     *    (WifiNetworkSpecifier). The first time Android shows a picker: the rider taps the dash cam once,
     *    and from then on Android connects it for RidePasca by itself, block list or not.
     *  (How and when it asks changed since: see the 24 Dec note below.)
     */
    private var cb: ConnectivityManager.NetworkCallback? = null

    @Volatile private var askAfter = 0L
    /**
     * 24 Dec, 5th try. While the phone is on the bike's Wi-Fi Direct, Samsung turns Wi-Fi auto-join off and
     * stops scanning by itself; our own scans are capped at 4 per 2 minutes and were not enough (the rider
     * still had to open the Wi-Fi list). Now the request for the dash cam stays out, without a time limit,
     * for the whole ride: Android itself keeps looking for it (its own scans, no cap) and joins it as soon
     * as it is there — the rider approved it once, so no picker (confirmed: no hourglass since 23 Dec).
     */
    private var apNoted = false
    private var nextScanAt = 0L

    private fun request() {
        main.removeCallbacks(retry)
        if (!wanted) return
        val ctx = app ?: return
        if (SimulatorTarget.target(ctx) != null) return
        if (!enabled(ctx)) { release(null); return }
        if (onDvrSubnet(ctx)) {
            if (!onDvr) { LogBus.log("[DVR-WIFI] phone is on the dash cam Wi-Fi"); onDvr = true; changed() }
            main.postDelayed(retry, RETRY_MS)
            return
        }
        // 23 Dec: the DVR's Wi-Fi comes up 30-60 s after the bike; checking every 30 s added up to a minute more.
        if (onDvr) { onDvr = false; changed() }
        // 24 Dec: when Wi-Fi Direct failed and the bike was joined as a normal Wi-Fi network, asking for
        // the dash cam took the phone off the bike every 7 s (endless "reconnecting"). Never do that.
        if (BikeLink.bikeOnPhoneWifi()) {
            if (!apNoted) LogBus.log("[DVR-WIFI] bike joined as a normal Wi-Fi (not Wi-Fi Direct) — not asking for the dash cam Wi-Fi, it would drop the bike")
            apNoted = true
            drop()
            main.postDelayed(retry, RETRY_MS)
            return
        }
        apNoted = false
        if (cb == null) {
            val ssid = ssid(ctx)
            if (ssid != null && android.os.SystemClock.elapsedRealtime() >= askAfter) ask(ctx, ssid)
        }
        // 24 Dec: Android drops the pending request after ~35 s when it has not seen the dash cam, and while
        // on the bike's Wi-Fi Direct it barely scans; it joined only after someone scanned (the Wi-Fi list).
        // So scan too, once every 30 s (Android allows 4 per 2 minutes).
        val now = android.os.SystemClock.elapsedRealtime()
        if (now >= nextScanAt) {
            @Suppress("DEPRECATION")
            val ok = try { (ctx.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager).startScan() } catch (_: Exception) { false }
            if (ok) nextScanAt = now + 30_000L
        }
        main.postDelayed(retry, FAST_MS)
    }

    private fun ask(ctx: Context, ssid: String) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return
        val pwd = pwd(ctx)
        val spec = android.net.wifi.WifiNetworkSpecifier.Builder().setSsid(ssid)
            .apply { if (pwd.isNotEmpty()) setWpa2Passphrase(pwd) }.build()
        val req = android.net.NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                LogBus.log("[DVR-WIFI] on the dash cam Wi-Fi '$ssid' (asked by RidePasca, local only — mobile data stays the internet)")
                main.postDelayed({ if (wanted) request() }, 1_500L)
            }
            override fun onLost(network: Network) {
                LogBus.log("[DVR-WIFI] dash cam Wi-Fi lost (bike off?) — still asking, Android joins it again when it is back")
                main.post { if (wanted) request() }
            }
            override fun onUnavailable() {
                LogBus.logThrottled("dvrwifi-down", "[DVR-WIFI] Android dropped the dash cam request (not seen) — asking again", 120_000L)
                askAfter = android.os.SystemClock.elapsedRealtime() + 2_000L
                main.post { cb = null; main.removeCallbacks(retry); main.postDelayed(retry, 2_500L) }
            }
        }
        try {
            cm.requestNetwork(req, callback)
            cb = callback
            LogBus.log("[DVR-WIFI] asking Android to join '$ssid' whenever it is in range (local only)")
        } catch (e: Exception) {
            LogBus.log("[DVR-WIFI] request failed: $e")
        }
    }

    private fun drop() {
        val c = cb ?: return
        cb = null
        try { app?.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(c) } catch (_: Exception) {}
    }

    @Volatile private var onDvr = false

    private fun onDvrSubnet(ctx: Context): Boolean {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return false
        val target = java.net.InetAddress.getByName(DvrLive.DEFAULT_HOST).address
        @Suppress("DEPRECATION")
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            val lp = cm.getLinkProperties(n) ?: continue
            for (la in lp.linkAddresses) {
                val a = la.address as? java.net.Inet4Address ?: continue
                if (a.address[0] == target[0] && a.address[1] == target[1] && a.address[2] == target[2]) {
                    learnFrom(ctx, n)
                    return true
                }
            }
        }
        return false
    }

    private fun release(why: String?) {
        main.removeCallbacks(retry)
        drop()
        askAfter = 0L
        onDvr = false
        if (why != null) LogBus.log("[DVR-WIFI] stopped watching the dash cam Wi-Fi ($why)")
    }
}

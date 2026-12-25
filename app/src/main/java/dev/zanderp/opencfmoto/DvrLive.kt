// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.SystemClock
import android.view.Surface
import java.net.Inet4Address
import java.net.InetAddress
import javax.net.SocketFactory

/**
 * 3.0-voge-cam · the Voge DVR's live view on the dash, instead of Android Auto.
 *
 * The DVR is a separate AIT dash cam with its own Wi-Fi (192.72.1.1, no login; see
 * Desktop\RideScreen\Dashcam\RISULTATI.txt). The phone joins that Wi-Fi as a normal network while
 * RideScreen projects to the dash over Wi-Fi Direct (verified on the Fold, 16 Dec 2026).
 *  - camera choice: GET /cgi-bin/Config.cgi?action=set&property=Camera.Preview.Source.1.Camid&value=front|rear
 *  - live view:     rtsp://<host>:554/liveRTSP/v1  (H.264 1280x720 ~22 fps), read by [RtspH264Client]
 * Decoded straight into the compositor's camera layer ([VideoPipeline.openCameraLayer]); Android Auto keeps
 * running behind it. If the DVR stops answering (it pauses ~10 s after some streams close) we retry.
 */
object DvrLive {
    enum class Cam(val value: String) { FRONT("front"), REAR("rear") }

    const val DEFAULT_HOST = "192.72.1.1"
    private const val PREFS = "dvr_cam"
    private const val KEY_HOST = "host"
    private const val KEY_REAR_MIRROR = "rear_mirror"
    private const val RETRY_MS = 3_000L

    /** Camera on the dash, or null when Android Auto (or the dashboard) is shown. */
    @Volatile var cam: Cam? = null
        private set

    /** Called on any thread when [cam] changes (UI refresh). */
    @Volatile var onChange: (() -> Unit)? = null

    @Volatile private var worker: Thread? = null
    @Volatile private var client: RtspH264Client? = null

    private fun log(s: String) = LogBus.log(s)

    /** DVR address: 192.72.1.1, or (debug) a PC running scripts/fake_voge_dvr.py. */
    fun host(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_HOST, null) ?: SimulatorTarget.ip(ctx) ?: DEFAULT_HOST

    fun setHost(ctx: Context, host: String?) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply {
            if (host.isNullOrBlank() || host == DEFAULT_HOST) remove(KEY_HOST) else putString(KEY_HOST, host)
        }.apply()
    }

    /** Android Auto is on the dash: the only mode with the camera layer. */
    fun available(): Boolean = AaVideoBridge.pipeline != null && ConnectionState.phase == Phase.STREAMING

    /** Show [which] camera on the dash. False if Android Auto isn't on the dash. */
    @Synchronized
    fun show(ctx: Context, which: Cam): Boolean {
        if (!DvrWifi.enabled(ctx)) { log("[CAM] cameras are switched off on the Home"); return false }
        if (!available()) {
            log("[CAM] camera needs Android Auto on the dash (phase ${ConnectionState.phase})")
            return false
        }
        val app = ctx.applicationContext
        if (DvrPlayback.active) DvrPlayback.stopAndWait()   // one user of the camera layer at a time
        val was = cam
        cam = which
        onChange?.invoke()
        if (worker?.isAlive == true) {
            if (was != which) { log("[CAM] switch to ${which.name.lowercase()}"); client?.close() }
        } else {
            log("[CAM] ${which.name.lowercase()} camera on the dash (DVR ${host(app)})")
            worker = Thread({ loop(app) }, "dvr-live").also { it.start() }
        }
        return true
    }

    /** Back to Android Auto. */
    @Synchronized
    fun stop() {
        pendingSwitch?.let { main.removeCallbacks(it) }; pendingSwitch = null
        if (cam == null) return
        cam = null
        log("[CAM] off — back to Android Auto")
        client?.close()
        onChange?.invoke()
    }

    /** Off, and wait (≤3 s) until the camera layer is free (before a recorded clip takes it). */
    fun stopAndWait() {
        stop()
        try { worker?.join(3_000) } catch (_: InterruptedException) {}
    }

    fun toggle(ctx: Context): Boolean = if (cam != null) { stop(); true } else show(ctx, Cam.FRONT)


    /** The label in the corner of the dash: which camera, and whether it is still connecting. */
    private fun setLabel(ctx: Context, pipe: VideoPipeline, which: Cam) {
        val name = ctx.getString(if (which == Cam.FRONT) R.string.dvr_cam_label_front else R.string.dvr_cam_label_rear)
        pipe.setCameraLabel(name, ctx.getString(R.string.dvr_cam_label_connecting, name))
        pipe.setCameraMirror(which == Cam.REAR && rearMirror(ctx))
    }

    /** RidePasca: the rear camera shown like a mirror (left = left). On unless switched off in the menu. */
    fun rearMirror(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_REAR_MIRROR, true)

    fun setRearMirror(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_REAR_MIRROR, on).apply()
        log("[CAM] rear camera as a mirror: $on")
        AaVideoBridge.pipeline?.let { if (cam == Cam.REAR) it.setCameraMirror(on) }
    }

    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var pendingSwitch: Runnable? = null
    /** A switch waits this long: the first tap of a ×2 gesture (e.g. Backward ×2 = camera off) must not reconnect. */
    private const val SWITCH_DELAY_MS = 350L

    /** Front ↔ rear while on, after [SWITCH_DELAY_MS] (cancelled by [stop]; a second tap in between cancels it). */
    fun switchCamera(ctx: Context) {
        if (cam == null) return
        val app = ctx.applicationContext
        val prev = pendingSwitch
        if (prev != null) { main.removeCallbacks(prev); pendingSwitch = null; return }
        val r = Runnable {
            pendingSwitch = null
            val c = cam ?: return@Runnable
            show(app, if (c == Cam.FRONT) Cam.REAR else Cam.FRONT)
        }
        pendingSwitch = r
        main.postDelayed(r, SWITCH_DELAY_MS)
    }

    private fun loop(ctx: Context) {
        var layerPipe: VideoPipeline? = null
        var surface: Surface? = null
        var camSet: Cam? = null
        var lastNet: Network? = null
        val host = host(ctx)
        try {
            while (true) {
                val want = cam ?: break
                val pipe = AaVideoBridge.pipeline
                if (pipe == null || ConnectionState.phase != Phase.STREAMING) {
                    log("[CAM] Android Auto left the dash — camera off")
                    cam = null; onChange?.invoke()
                    break
                }
                if (pipe !== layerPipe) {
                    layerPipe?.closeCameraLayer()
                    surface = pipe.openCameraLayer(1280, 720)
                    layerPipe = pipe
                    if (surface == null) { log("[CAM] no camera layer (compositor not ready)"); cam = null; onChange?.invoke(); break }
                }
                setLabel(ctx, pipe, want)
                var dec: AvcDecoder? = null
                val t0 = SystemClock.elapsedRealtime()
                try {
                    val net = findNetwork(ctx, host)
                    lastNet = net
                    if (camSet != want) {
                        try {
                            setCamera(net, host, want)
                            camSet = want
                        } catch (e: Exception) {
                            // Front is the DVR's default: the live view can still start without the command.
                            log("[CAM] camera command failed: ${e.javaClass.simpleName} ${e.message ?: ""}")
                            if (want == Cam.REAR) throw e
                        }
                    }
                    val c = RtspH264Client("rtsp://$host:554/liveRTSP/v1", net?.socketFactory ?: SocketFactory.getDefault()) { log(it) }
                    client = c
                    if (cam != want) continue   // switched while we were setting up
                    c.onSdp = { sdp ->
                        dec?.release()
                        dec = AvcDecoder(surface!!, sdp.sps, sdp.pps) { w, h -> layerPipe?.setCameraSize(w, h) }
                    }
                    c.onAccessUnit = { au, us -> dec?.feed(au, us) }
                    c.run()
                } catch (e: Exception) {
                    if (cam == want) log("[CAM] stream lost after ${(SystemClock.elapsedRealtime() - t0) / 1000}s: ${e.javaClass.simpleName} ${e.message ?: ""} — retry in ${RETRY_MS / 1000}s")
                } finally {
                    client = null
                    dec?.release()
                }
                if (cam == null) break
                if (cam == want) Thread.sleep(RETRY_MS)
            }
        } catch (_: InterruptedException) {
        } finally {
            layerPipe?.closeCameraLayer()
            // Leave the DVR as we found it: its live view on the front camera.
            if (camSet == Cam.REAR) try { setCamera(lastNet, host, Cam.FRONT) } catch (_: Exception) {}
            worker = null
        }
    }

    /** The Wi-Fi network the DVR is on (same subnet as [host]); null → the default network. */
    internal fun findNetwork(ctx: Context, host: String): Network? {
        val target = try { InetAddress.getByName(host) as? Inet4Address } catch (_: Exception) { null } ?: return null
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
            val lp = cm.getLinkProperties(n) ?: continue
            for (la in lp.linkAddresses) {
                val a = la.address as? Inet4Address ?: continue
                if (sameSubnet(a, target, la.prefixLength)) { if (host == DEFAULT_HOST) DvrWifi.learnFrom(ctx, n); return n }
            }
        }
        log("[CAM] no Wi-Fi network on the DVR's subnet ($host) — is the phone on the DVR Wi-Fi? Trying the default network")
        return null
    }

    internal fun sameSubnet(a: Inet4Address, b: Inet4Address, prefix: Int): Boolean {
        val ia = a.address; val ib = b.address
        var bits = prefix.coerceIn(0, 32)
        for (i in 0 until 4) {
            val m = if (bits >= 8) 0xff else ((0xff shl (8 - bits)) and 0xff)
            if ((ia[i].toInt() and m) != (ib[i].toInt() and m)) return false
            bits = (bits - 8).coerceAtLeast(0)
        }
        return true
    }

    /**
     * Which camera the DVR's live view shows (the only "set" we send; tested 16 Dec, recording unaffected).
     * A plain HTTP/1.0 GET over a socket of the DVR's network: no cleartext policy in the way, any host.
     */
    private fun setCamera(net: Network?, host: String, which: Cam) {
        val path = "/cgi-bin/Config.cgi?action=set&property=Camera.Preview.Source.1.Camid&value=${which.value}"
        val sock = (net?.socketFactory ?: SocketFactory.getDefault()).createSocket()
        try {
            sock.connect(java.net.InetSocketAddress(host, 80), 4000)
            sock.soTimeout = 4000
            sock.getOutputStream().apply {
                write("GET $path HTTP/1.0\r\nHost: $host\r\nConnection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                flush()
            }
            val reply = sock.getInputStream().readBytes().toString(Charsets.ISO_8859_1)
            val status = reply.substringBefore("\r\n")
            val body = reply.substringAfter("\r\n\r\n", "").trim().replace('\n', ' ')
            log("[CAM] DVR live view → ${which.value}: $status | $body")
            if (!status.contains(" 200")) throw java.io.IOException("DVR answered $status")
        } finally {
            try { sock.close() } catch (_: Exception) {}
        }
    }
}

/** H.264 → Surface. Waits for a keyframe; reports the real picture size once the decoder knows it. */
private class AvcDecoder(surface: Surface, sps: ByteArray?, pps: ByteArray?, private val onSize: (Int, Int) -> Unit) {
    private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val info = MediaCodec.BufferInfo()
    private var gotKey = false
    private var fed = 0
    private var rendered = 0
    private var dropped = 0
    private var lastStats = SystemClock.elapsedRealtime()
    private var released = false

    init {
        val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1280, 720)
        fun annexB(n: ByteArray) = java.nio.ByteBuffer.wrap(byteArrayOf(0, 0, 0, 1) + n)
        if (sps != null && pps != null) { f.setByteBuffer("csd-0", annexB(sps)); f.setByteBuffer("csd-1", annexB(pps)) }
        if (android.os.Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        codec.configure(f, surface, null, 0)
        codec.start()
    }

    private fun isKey(au: ByteArray): Boolean {
        var i = 0
        while (i + 4 < au.size) {
            if (au[i].toInt() == 0 && au[i + 1].toInt() == 0 && au[i + 2].toInt() == 0 && au[i + 3].toInt() == 1) {
                val t = au[i + 4].toInt() and 0x1f
                if (t == 5 || t == 7) return true
                i += 4
            } else i++
        }
        return false
    }

    fun feed(au: ByteArray, us: Long) {
        if (released) return
        if (!gotKey) { if (!isKey(au)) return; gotKey = true; LogBus.log("[CAM] first keyframe from the DVR") }
        val idx = codec.dequeueInputBuffer(30_000)
        if (idx < 0) { dropped++ } else {
            val buf = codec.getInputBuffer(idx) ?: return
            buf.clear()
            if (au.size > buf.capacity()) { codec.queueInputBuffer(idx, 0, 0, us, 0); dropped++; return }
            buf.put(au)
            codec.queueInputBuffer(idx, 0, au.size, us, 0)
            fed++
        }
        drain()
        val now = SystemClock.elapsedRealtime()
        if (now - lastStats >= 10_000) {
            LogBus.log("[CAM] 10 s: fed $fed, shown $rendered, dropped $dropped (${rendered / 10} fps)")
            fed = 0; rendered = 0; dropped = 0; lastStats = now
        }
    }

    private fun drain() {
        while (true) {
            val o = codec.dequeueOutputBuffer(info, 0)
            when {
                o >= 0 -> { codec.releaseOutputBuffer(o, true); rendered++ }
                o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = codec.outputFormat
                    var w = f.getInteger(MediaFormat.KEY_WIDTH)
                    var h = f.getInteger(MediaFormat.KEY_HEIGHT)
                    if (f.containsKey("crop-right") && f.containsKey("crop-left")) w = f.getInteger("crop-right") - f.getInteger("crop-left") + 1
                    if (f.containsKey("crop-bottom") && f.containsKey("crop-top")) h = f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1
                    LogBus.log("[CAM] picture ${w}x$h")
                    onSize(w, h)
                }
                else -> return
            }
        }
    }

    fun release() {
        if (released) return
        released = true
        try { codec.stop() } catch (_: Exception) {}
        try { codec.release() } catch (_: Exception) {}
    }
}

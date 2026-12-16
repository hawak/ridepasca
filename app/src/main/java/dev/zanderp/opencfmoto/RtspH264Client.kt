// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.util.Base64
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * Minimal RTSP client for one H.264 video track, RTP interleaved over the RTSP TCP connection
 * (no UDP: the DVR answers it, and one socket is easy to bind to the DVR's Wi-Fi network).
 *
 * Written for the Voge DVR (AIT "Video streaming by the AIT Streamer", rtsp://192.72.1.1:554/liveRTSP/v1),
 * whose Session header is "ID; timeout = 60" (spaces) — a format stricter parsers refuse.
 *
 * [run] blocks until [close] or an error; access units (Annex-B, start codes included) go to [onAccessUnit].
 */
class RtspH264Client(
    private val url: String,
    private val socketFactory: SocketFactory,
    private val log: (String) -> Unit,
) {
    class Sdp(val control: String?, val sps: ByteArray?, val pps: ByteArray?)

    @Volatile private var socket: Socket? = null
    @Volatile private var closed = false
    private var cseq = 0
    private var session: String? = null
    private lateinit var out: OutputStream
    private lateinit var input: DataInputStream

    /** Called once after DESCRIBE with the SPS/PPS from the SDP (may be null: then they come in-band). */
    var onSdp: ((Sdp) -> Unit)? = null
    /** One complete access unit (Annex-B) and its RTP timestamp in microseconds. */
    var onAccessUnit: ((ByteArray, Long) -> Unit)? = null

    fun close() {
        closed = true
        try { socket?.close() } catch (_: Exception) {}
    }

    fun run() {
        val u = java.net.URI(url)
        val host = u.host
        val port = if (u.port > 0) u.port else 554
        val s = socketFactory.createSocket()
        socket = s
        if (closed) { s.close(); return }
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(host, port), 5000)
        s.soTimeout = 8000
        out = s.getOutputStream()
        input = DataInputStream(BufferedInputStream(s.getInputStream(), 64 * 1024))
        try {
            request("OPTIONS", url)
            val desc = request("DESCRIBE", url, "Accept: application/sdp\r\n")
            if (desc.status != 200) throw IllegalStateException("DESCRIBE ${desc.status}")
            val base = desc.headers["content-base"]?.trim() ?: url
            val sdp = parseSdp(desc.body)
            onSdp?.invoke(sdp)
            val trackUrl = resolveControl(base, sdp.control)
            val setup = request("SETUP", trackUrl, "Transport: RTP/AVP/TCP;unicast;interleaved=0-1\r\n")
            if (setup.status != 200) throw IllegalStateException("SETUP ${setup.status}")
            session = setup.headers["session"]?.substringBefore(';')?.trim()
            val timeoutS = setup.headers["session"]?.substringAfter("timeout", "")?.filter { it.isDigit() }?.toIntOrNull() ?: 60
            val play = request("PLAY", base, "Range: npt=0.000-\r\n")
            if (play.status != 200) throw IllegalStateException("PLAY ${play.status}")
            log("[CAM] RTSP playing $trackUrl (session timeout ${timeoutS}s)")
            readLoop(base, (timeoutS * 1000L / 3).coerceIn(5_000L, 30_000L))
        } finally {
            if (!closed) try { sendOnly("TEARDOWN", url) } catch (_: Exception) {}
            try { s.close() } catch (_: Exception) {}
        }
    }

    private class Response(val status: Int, val headers: Map<String, String>, val body: String)

    private fun sendOnly(method: String, target: String, extra: String = "") {
        cseq++
        val sb = StringBuilder("$method $target RTSP/1.0\r\nCSeq: $cseq\r\nUser-Agent: RideScreen\r\n")
        session?.let { sb.append("Session: $it\r\n") }
        sb.append(extra).append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        out.flush()
    }

    private fun request(method: String, target: String, extra: String = ""): Response {
        sendOnly(method, target, extra)
        while (true) {
            val first = input.readUnsignedByte()
            if (first == '$'.code) { skipInterleaved(); continue }
            return readResponse(first)
        }
    }

    private fun readLine(firstByte: Int = -1): String {
        val b = ByteArrayOutputStream()
        if (firstByte >= 0) b.write(firstByte)
        while (true) {
            val c = input.readUnsignedByte()
            if (c == '\n'.code) break
            if (c != '\r'.code) b.write(c)
            if (b.size() > 8192) throw IllegalStateException("RTSP line too long")
        }
        return b.toString(Charsets.ISO_8859_1.name())
    }

    private fun readResponse(firstByte: Int): Response {
        val status = readLine(firstByte)
        if (!status.startsWith("RTSP/")) throw IllegalStateException("not RTSP: ${status.take(60)}")
        val code = status.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine()
            if (line.isEmpty()) break
            val i = line.indexOf(':')
            if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (len > 0) ByteArray(len).also { input.readFully(it) }.toString(Charsets.ISO_8859_1) else ""
        return Response(code, headers, body)
    }

    private fun skipInterleaved() {
        input.readUnsignedByte()
        val len = input.readUnsignedShort()
        input.skipBytes(len)
    }

    private fun readLoop(base: String, keepAliveMs: Long) {
        var lastKeepAlive = System.currentTimeMillis()
        val depack = H264Depacketizer { au, ts -> onAccessUnit?.invoke(au, ts) }
        var buf = ByteArray(2048)
        while (!closed) {
            val now = System.currentTimeMillis()
            if (now - lastKeepAlive >= keepAliveMs) {
                sendOnly("GET_PARAMETER", base)   // its reply is read (and ignored) below
                lastKeepAlive = now
            }
            val first = input.readUnsignedByte()
            if (first != '$'.code) { readResponse(first); continue }
            val channel = input.readUnsignedByte()
            val len = input.readUnsignedShort()
            if (len > buf.size) buf = ByteArray(len)
            input.readFully(buf, 0, len)
            if (channel == 0) depack.onRtp(buf, len)
        }
    }

    companion object {
        fun resolveControl(base: String, control: String?): String {
            if (control.isNullOrBlank() || control == "*") return base
            if (control.startsWith("rtsp://", ignoreCase = true)) return control
            return if (base.endsWith("/")) base + control else "$base/$control"
        }

        /** First H.264 video track: its a=control and the SPS/PPS from sprop-parameter-sets. */
        fun parseSdp(sdp: String): Sdp {
            var inVideo = false
            var control: String? = null
            var sps: ByteArray? = null
            var pps: ByteArray? = null
            for (raw in sdp.lines()) {
                val line = raw.trim()
                if (line.startsWith("m=")) { if (inVideo && control != null) break; inVideo = line.startsWith("m=video") }
                if (!inVideo) continue
                if (line.startsWith("a=control:")) control = line.removePrefix("a=control:").trim()
                val sp = Regex("sprop-parameter-sets=([^;\\s]+)").find(line)?.groupValues?.get(1)
                if (sp != null) {
                    val parts = sp.split(',').mapNotNull { p -> try { Base64.decode(p, Base64.DEFAULT) } catch (_: Exception) { null } }
                    sps = parts.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1f) == 7 }
                    pps = parts.firstOrNull { it.isNotEmpty() && (it[0].toInt() and 0x1f) == 8 }
                }
            }
            return Sdp(control, sps, pps)
        }
    }
}

/**
 * RTP (RFC 6184) → H.264 access units. Handles single NAL, STAP-A and FU-A, which is what the DVR
 * sends. An access unit ends at the RTP marker bit or when the timestamp changes; a lost FU-A
 * fragment drops that NAL.
 */
class H264Depacketizer(private val emit: (ByteArray, Long) -> Unit) {
    private val au = ByteArrayOutputStream(256 * 1024)
    private var auTs = -1L
    private val fu = ByteArrayOutputStream(256 * 1024)
    private var fuOk = false
    private var lastSeq = -1
    private var tsBase = -1L

    private fun startCode() { au.write(0); au.write(0); au.write(0); au.write(1) }

    private fun flush() {
        if (au.size() > 0 && auTs >= 0) {
            if (tsBase < 0) tsBase = auTs
            val us = ((auTs - tsBase) and 0xffffffffL) * 1000L / 90L   // 90 kHz clock
            emit(au.toByteArray(), us)
        }
        au.reset()
    }

    fun onRtp(p: ByteArray, len: Int) {
        if (len < 12 || (p[0].toInt() and 0xc0) != 0x80) return
        val cc = p[0].toInt() and 0x0f
        val ext = (p[0].toInt() and 0x10) != 0
        val pad = (p[0].toInt() and 0x20) != 0
        val marker = (p[1].toInt() and 0x80) != 0
        val seq = ((p[2].toInt() and 0xff) shl 8) or (p[3].toInt() and 0xff)
        val ts = ((p[4].toLong() and 0xff) shl 24) or ((p[5].toLong() and 0xff) shl 16) or
            ((p[6].toLong() and 0xff) shl 8) or (p[7].toLong() and 0xff)
        var off = 12 + cc * 4
        var end = len
        if (ext) {
            if (off + 4 > len) return
            val extLen = ((p[off + 2].toInt() and 0xff) shl 8) or (p[off + 3].toInt() and 0xff)
            off += 4 + extLen * 4
        }
        if (pad) end -= (p[len - 1].toInt() and 0xff)
        if (off >= end) return
        if (lastSeq >= 0 && seq != ((lastSeq + 1) and 0xffff)) fuOk = false   // lost packet: drop a FU in progress
        lastSeq = seq
        if (auTs >= 0 && ts != auTs) flush()
        auTs = ts
        val type = p[off].toInt() and 0x1f
        when (type) {
            in 1..23 -> { startCode(); au.write(p, off, end - off) }
            24 -> {   // STAP-A
                var i = off + 1
                while (i + 2 <= end) {
                    val n = ((p[i].toInt() and 0xff) shl 8) or (p[i + 1].toInt() and 0xff)
                    i += 2
                    if (n <= 0 || i + n > end) break
                    startCode(); au.write(p, i, n)
                    i += n
                }
            }
            28 -> {   // FU-A
                if (off + 2 > end) return
                val fuHeader = p[off + 1].toInt()
                val start = (fuHeader and 0x80) != 0
                val stop = (fuHeader and 0x40) != 0
                if (start) {
                    fu.reset()
                    fu.write((p[off].toInt() and 0xe0) or (fuHeader and 0x1f))
                    fuOk = true
                }
                if (fuOk) fu.write(p, off + 2, end - off - 2)
                if (stop && fuOk) {
                    startCode(); fu.writeTo(au)
                    fu.reset(); fuOk = false
                }
            }
        }
        if (marker) flush()
    }
}

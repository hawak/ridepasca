// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import android.net.Network
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.SocketFactory

/**
 * 3.0-voge-cam · the Voge DVR's recorded clips: list them, copy one to the phone, then [DvrPlayback] shows it
 * on the dash. A clip can't be streamed: the DVR sends ~0.65 MB/s during projection, a clip needs ~1.4 MB/s.
 *
 * Verified on the real DVR (15-16 Dec 2026, Desktop\RideScreen\Dashcam\RISULTATI.txt):
 *  - list:  /cgi-bin/Config.cgi?action=dir&property=DCIM|Event&format=all&count=N&from=K → XML
 *           <file><name>/SD/Normal/F/FILE261206-115440-001177F.MP4</name><format size="1920x1080" fps="30"
 *           time="60.2">MP4</format><size>83361792</size><attr>RW</attr><time>2026-12-06 11:54:40</time></file>
 *           … <amount>n</amount>. Only front files are listed.
 *  - file:  GET the <name> path (Range works). Rear: same name with R, /SD/Normal/R/…R.MP4.
 */
object DvrClips {
    class Clip(val path: String, val time: String, val seconds: Double, val size: Long, val event: Boolean) {
        /** File name of the front clip, e.g. FILE261206-115440-001177F.MP4. */
        val name: String get() = path.substringAfterLast('/')
        fun pathFor(rear: Boolean): String =
            if (!rear) path else path.replace("/F/", "/R/").replace(Regex("F(\\.MP4)$", RegexOption.IGNORE_CASE), "R$1")
        fun fileName(rear: Boolean): String = pathFor(rear).substringAfterLast('/')
    }

    private const val PAGE = 16
    private const val MAX_PAGES = 60
    /** Copies kept on the phone (oldest deleted first): a 1-minute front clip is ~83 MB. */
    private const val CACHE_LIMIT = 2_000_000_000L

    private fun log(s: String) = LogBus.log(s)

    fun dir(ctx: Context): File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "dvr").apply { mkdirs() }

    fun local(ctx: Context, clip: Clip, rear: Boolean): File = File(dir(ctx), clip.fileName(rear))

    /** All clips of a folder (Normal or Event), newest first. Network I/O: call off the main thread. */
    fun list(ctx: Context, event: Boolean): List<Clip> {
        val host = DvrLive.host(ctx)
        val net = DvrLive.findNetwork(ctx, host)
        // The real SR450X DVR (18 Dec 2026 garage test) answered 404 on the normal list while the event list
        // (one page) worked: a page past the last clip is a 404 there, not an empty list. So a failed page
        // after the first just ends the list; a failed first page tries the folder's other name.
        var lastError: IOException? = null
        for (prop in if (event) listOf("Event") else listOf("DCIM", "Normal")) {
            val out = ArrayList<Clip>()
            var from = 0
            var ok = true
            for (page in 0 until MAX_PAGES) {
                val path = "/cgi-bin/Config.cgi?action=dir&property=$prop&format=all&count=$PAGE&from=$from"
                val xml = Http.get(net, host, path).use { r ->
                    if (r.status != 200) {
                        log("[CLIPS] $path → HTTP ${r.status}")
                        null
                    } else r.body.readBytes().toString(Charsets.UTF_8)
                }
                if (xml == null) {
                    if (page == 0) { ok = false; lastError = IOException("HTTP"); break }
                    break   // past the last page
                }
                val got = parse(xml, event)
                out += got
                if (got.size < PAGE) break
                from += got.size
            }
            if (!ok) continue
            log("[CLIPS] ${if (event) "event" else "normal"} list ($prop): ${out.size} clip(s) from $host")
            return out.distinctBy { it.path }.sortedByDescending { it.time }
        }
        throw lastError ?: IOException("HTTP")
    }

    internal fun parse(xml: String, event: Boolean): List<Clip> =
        Regex("<file>(.*?)</file>", RegexOption.DOT_MATCHES_ALL).findAll(xml).mapNotNull { m ->
            val f = m.groupValues[1]
            fun tag(t: String) = Regex("<$t[^>]*>(.*?)</$t>", RegexOption.DOT_MATCHES_ALL).find(f)?.groupValues?.get(1)?.trim()
            val name = tag("name") ?: return@mapNotNull null
            val secs = Regex("time=\"([0-9.]+)\"").find(f)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
            Clip(name, tag("time") ?: "", secs, tag("size")?.toLongOrNull() ?: 0L, event)
        }.toList()

    // ── download (one at a time) ────────────────────────────────────────────────────────────────

    class Progress(val clip: Clip, val rear: Boolean, val done: Long, val total: Long, val bytesPerSec: Long)

    @Volatile var current: Progress? = null
        private set
    /** Main-thread-agnostic listener: progress (null = finished or idle). */
    @Volatile var onProgress: ((Progress?) -> Unit)? = null
    @Volatile private var cancel = false
    @Volatile private var worker: Thread? = null

    fun busy(): Boolean = worker?.isAlive == true

    fun cancel() { cancel = true }

    /**
     * Copy [clip] ([rear] camera) to the phone, resuming a partial copy. [done] runs on the worker thread with
     * the file, or null and the error.
     */
    @Synchronized
    fun download(ctx: Context, clip: Clip, rear: Boolean, done: (File?, String?) -> Unit): Boolean {
        if (busy()) return false
        val app = ctx.applicationContext
        cancel = false
        worker = Thread({
            var result: File? = null
            var err: String? = null
            try { result = fetch(app, clip, rear) } catch (e: Exception) {
                err = if (cancel) null else "${e.javaClass.simpleName}: ${e.message ?: ""}"
                log("[CLIPS] download ${clip.fileName(rear)} ${if (cancel) "cancelled" else "failed: $err"}")
            }
            current = null
            onProgress?.invoke(null)
            done(result, err)
        }, "dvr-clip").also { it.start() }
        return true
    }

    private fun fetch(ctx: Context, clip: Clip, rear: Boolean): File {
        val dest = local(ctx, clip, rear)
        if (dest.exists() && dest.length() > 0) return dest
        val part = File(dest.path + ".part")
        val host = DvrLive.host(ctx)
        val net = DvrLive.findNetwork(ctx, host)
        prune(ctx)
        var attempt = 0
        while (true) {
            attempt++
            val have = if (part.exists()) part.length() else 0L
            try {
                Http.get(net, host, clip.pathFor(rear), if (have > 0) have else null).use { r ->
                    val resumed = r.status == 206
                    if (r.status != 200 && !resumed) throw IOException("DVR answered ${r.status} for ${clip.pathFor(rear)}")
                    val start = if (resumed) have else 0L
                    val total = start + (r.length ?: (if (!rear) clip.size - start else -1L))
                    log("[CLIPS] ${clip.fileName(rear)}: ${if (resumed) "resume at ${have / 1024} KB" else "start"}, ${if (total > 0) "${total / 1024} KB" else "size ?"}")
                    java.io.FileOutputStream(part, resumed).use { out ->
                        val buf = ByteArray(64 * 1024)
                        var got = start
                        val t0 = android.os.SystemClock.elapsedRealtime()
                        var last = 0L
                        while (true) {
                            if (cancel) throw IOException("cancelled")
                            val n = r.body.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            got += n
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (now - last >= 300) {
                                last = now
                                val rate = ((got - start) * 1000 / maxOf(1L, now - t0))
                                current = Progress(clip, rear, got, total, rate).also { p -> onProgress?.invoke(p) }
                            }
                        }
                        if (total > 0 && got < total) throw IOException("short read: $got of $total")
                        val secs = (android.os.SystemClock.elapsedRealtime() - t0) / 1000.0
                        log("[CLIPS] ${clip.fileName(rear)}: ${got / 1024} KB in ${"%.1f".format(secs)} s (${"%.2f".format((got - start) / 1e6 / maxOf(secs, 0.001))} MB/s)")
                    }
                }
                if (!part.renameTo(dest)) throw IOException("rename failed")
                return dest
            } catch (e: Exception) {
                if (cancel || attempt >= 3) throw e
                log("[CLIPS] ${clip.fileName(rear)}: ${e.message} — retry $attempt in 3 s (resume)")
                Thread.sleep(3_000)   // the DVR may pause ~10 s after a live view closes
            }
        }
    }

    /** Keeps the copies under [CACHE_LIMIT], oldest first. */
    private fun prune(ctx: Context) {
        val files = dir(ctx).listFiles()?.filter { it.isFile }?.sortedBy { it.lastModified() } ?: return
        var total = files.sumOf { it.length() }
        for (f in files) {
            if (total <= CACHE_LIMIT) break
            total -= f.length()
            if (f.delete()) log("[CLIPS] removed old copy ${f.name}")
        }
    }

    // ── plain HTTP/1.1 over the DVR's network (no cleartext policy in the way, any host) ─────────

    internal class Http(private val sock: Socket, val status: Int, val length: Long?, val body: InputStream) : AutoCloseable {
        override fun close() { try { sock.close() } catch (_: Exception) {} }

        companion object {
            fun get(net: Network?, host: String, path: String, rangeFrom: Long? = null): Http {
                val sock = (net?.socketFactory ?: SocketFactory.getDefault()).createSocket()
                try {
                    sock.connect(InetSocketAddress(host, 80), 5_000)
                    sock.soTimeout = 15_000
                    sock.receiveBufferSize = 512 * 1024
                    val req = StringBuilder("GET $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\n")
                    if (rangeFrom != null) req.append("Range: bytes=$rangeFrom-\r\n")
                    req.append("\r\n")
                    sock.getOutputStream().apply { write(req.toString().toByteArray(Charsets.ISO_8859_1)); flush() }
                    val input = java.io.BufferedInputStream(sock.getInputStream(), 64 * 1024)
                    val statusLine = readLine(input) ?: throw IOException("no reply")
                    val status = statusLine.split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException("bad reply: $statusLine")
                    var length: Long? = null
                    var chunked = false
                    while (true) {
                        val h = readLine(input) ?: break
                        if (h.isEmpty()) break
                        val k = h.substringBefore(':').trim().lowercase()
                        val v = h.substringAfter(':', "").trim()
                        if (k == "content-length") length = v.toLongOrNull()
                        if (k == "transfer-encoding" && v.contains("chunked", true)) chunked = true
                    }
                    if (chunked) length = null
                    val body: InputStream = if (chunked) Chunked(input) else if (length != null) Limited(input, length) else input
                    return Http(sock, status, length, body)
                } catch (e: Exception) {
                    try { sock.close() } catch (_: Exception) {}
                    throw e
                }
            }

            private fun readLine(i: InputStream): String? {
                val sb = StringBuilder()
                while (true) {
                    val c = i.read()
                    if (c < 0) return if (sb.isEmpty()) null else sb.toString()
                    if (c == '\n'.code) return sb.toString().trimEnd('\r')
                    sb.append(c.toChar())
                }
            }
        }

        private class Limited(private val i: InputStream, private var left: Long) : InputStream() {
            override fun read(): Int = if (left <= 0) -1 else i.read().also { if (it >= 0) left-- }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (left <= 0) return -1
                val n = i.read(b, off, minOf(len.toLong(), left).toInt())
                if (n > 0) left -= n
                return n
            }
        }

        private class Chunked(private val i: InputStream) : InputStream() {
            private var left = 0L
            private var eof = false
            private fun next(): Boolean {
                if (eof) return false
                if (left == 0L) {
                    var line = readLine(i) ?: return false.also { eof = true }
                    if (line.isEmpty()) line = readLine(i) ?: return false.also { eof = true }
                    left = line.substringBefore(';').trim().toLongOrNull(16) ?: 0L
                    if (left == 0L) { eof = true; return false }
                }
                return true
            }
            override fun read(): Int { if (!next()) return -1; return i.read().also { if (it >= 0) left-- } }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!next()) return -1
                val n = i.read(b, off, minOf(len.toLong(), left).toInt())
                if (n > 0) left -= n
                return n
            }
        }
    }
}

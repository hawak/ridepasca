// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import java.io.File

/**
 * 3.0-voge-cam · a recorded DVR clip (copied to the phone by [DvrClips]) played on the dash, in the same
 * compositor camera layer as the live view ([DvrLive]); Android Auto keeps running behind it. Video only
 * (Android Auto keeps the audio). Only while stopped: refused above [START_MAX_KMH], stopped above [STOP_KMH].
 *
 * Keys (see MediaButtonBridge): OK = pause / play, forward / back = ±[SEEK_MS], Back / Home / camera key = stop.
 */
object DvrPlayback {
    const val SEEK_MS = 10_000L
    private const val START_MAX_KMH = 5.0
    private const val STOP_KMH = 10.0

    enum class Result { OK, NO_DASH, MOVING, BAD_FILE }

    @Volatile var active = false
        private set
    @Volatile var paused = false
        private set
    /** Called on any thread when playback starts / stops / pauses. */
    @Volatile var onChange: (() -> Unit)? = null

    @Volatile private var stopReq = false
    @Volatile private var seekDeltaUs = 0L
    @Volatile private var worker: Thread? = null

    private fun log(s: String) = LogBus.log(s)

    /** Ground speed from the phone GPS (cached ~1 s), null when unknown. */
    private fun speed(ctx: Context): Double? = try { DashPhone.gps(ctx)?.speedKmh } catch (_: Exception) { null }

    /** Play [file] on the dash, titled [title] (e.g. "FRONT 17/12 10:00"). */
    @Synchronized
    fun play(ctx: Context, file: File, title: String, rear: Boolean = false): Result {
        if (!DvrLive.available()) return Result.NO_DASH
        val app = ctx.applicationContext
        val v = speed(app)
        if (v != null && v > START_MAX_KMH) { log("[CLIPS] not played: moving (${v.toInt()} km/h)"); return Result.MOVING }
        if (!file.exists()) return Result.BAD_FILE
        stopAndWait()
        DvrLive.stopAndWait()
        stopReq = false; paused = false; seekDeltaUs = 0
        active = true
        onChange?.invoke()
        worker = Thread({ run(app, file, title, rear) }, "dvr-play").also { it.start() }
        return Result.OK
    }

    fun stop() {
        if (!active) return
        stopReq = true
    }

    /** Stop and wait (≤3 s) until the camera layer is free. */
    fun stopAndWait() {
        stop()
        try { worker?.join(3_000) } catch (_: InterruptedException) {}
    }

    fun togglePause() {
        if (!active) return
        paused = !paused
        log("[CLIPS] ${if (paused) "pause" else "play"}")
        onChange?.invoke()
    }

    fun seek(deltaMs: Long) {
        if (!active) return
        seekDeltaUs += deltaMs * 1000
    }

    private fun fmt(us: Long): String { val s = (us / 1_000_000).coerceAtLeast(0); return "%d:%02d".format(s / 60, s % 60) }

    private fun run(ctx: Context, file: File, title: String, rear: Boolean) {
        val pipe = AaVideoBridge.pipeline
        var ex: MediaExtractor? = null
        var codec: MediaCodec? = null
        var layer = false
        try {
            if (pipe == null) return
            ex = MediaExtractor().apply { setDataSource(file.path) }
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                ?: run { log("[CLIPS] ${file.name}: no video track"); return }
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val w = fmt.getInteger(MediaFormat.KEY_WIDTH)
            val h = fmt.getInteger(MediaFormat.KEY_HEIGHT)
            val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
            val surface = pipe.openCameraLayer(w, h) ?: run { log("[CLIPS] no camera layer (compositor not ready)"); return }
            layer = true
            pipe.setCameraLabel(title, ctx.getString(R.string.dvr_clip_label_loading, title))
            pipe.setCameraMirror(rear && DvrLive.rearMirror(ctx))
            val c = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec = c
            c.configure(fmt, surface, null, 0)
            c.start()
            log("[CLIPS] playing ${file.name} on the dash (${w}x$h, ${fmt(durUs)})")

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var anchorWall = -1L        // elapsedRealtime (µs) of anchorPts
            var anchorPts = 0L
            var skipUntilUs = -1L       // after a seek: decode, don't show, frames before the target
            var posUs = 0L
            var lastLabel = 0L
            var lastSpeed = 0L
            var shownPaused = false
            var endedAt = 0L
            var showOne = false         // paused + seek: decode and show the frame at the new position
            while (!stopReq) {
                val now = SystemClock.elapsedRealtime()
                if (AaVideoBridge.pipeline !== pipe || ConnectionState.phase != Phase.STREAMING) { log("[CLIPS] Android Auto left the dash — stop"); break }
                if (now - lastSpeed >= 1_000) {
                    lastSpeed = now
                    val v = speed(ctx)
                    if (v != null && v > STOP_KMH) { log("[CLIPS] moving (${v.toInt()} km/h) — playback stopped"); break }
                }
                // Label: title · position / duration (‖ when paused); redrawn twice a second at most.
                if (now - lastLabel >= 500 || shownPaused != paused) {
                    lastLabel = now; shownPaused = paused
                    val text = "$title · ${fmt(posUs)} / ${fmt(durUs)}" + if (paused) "  ‖" else ""
                    pipe.setCameraLabel(text, text, newPicture = false)
                }
                val d = seekDeltaUs
                if (d != 0L) {
                    seekDeltaUs -= d
                    val target = (posUs + d).coerceIn(0L, maxOf(0L, durUs - 500_000))
                    ex.seekTo(target, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    c.flush()
                    inputDone = false; endedAt = 0
                    skipUntilUs = target; anchorWall = -1
                    posUs = target
                    showOne = paused
                    log("[CLIPS] seek → ${fmt(target)}")
                    continue
                }
                if (endedAt > 0) {
                    if (now - endedAt >= 2_000) { log("[CLIPS] end of clip"); break }
                    Thread.sleep(50); continue
                }
                if (paused && !showOne) { anchorWall = -1; Thread.sleep(40); continue }
                if (!inputDone) {
                    val i = c.dequeueInputBuffer(5_000)
                    if (i >= 0) {
                        val n = ex.readSampleData(c.getInputBuffer(i)!!, 0)
                        if (n < 0) { c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                        else { c.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = c.dequeueOutputBuffer(info, 5_000)
                if (o >= 0) {
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val pts = info.presentationTimeUs
                    if (eos) { c.releaseOutputBuffer(o, false); endedAt = now; posUs = durUs; continue }
                    if (skipUntilUs >= 0 && pts < skipUntilUs) { c.releaseOutputBuffer(o, false); continue }
                    skipUntilUs = -1
                    if (showOne) { c.releaseOutputBuffer(o, true); posUs = pts; showOne = false; lastLabel = 0; continue }
                    if (anchorWall < 0) { anchorWall = SystemClock.elapsedRealtime() * 1000; anchorPts = pts }
                    val dueUs = anchorWall + (pts - anchorPts)
                    while (!stopReq && seekDeltaUs == 0L && !paused) {
                        val wait = dueUs - SystemClock.elapsedRealtime() * 1000
                        if (wait <= 0) break
                        Thread.sleep(minOf(wait / 1000, 20L).coerceAtLeast(1L))
                    }
                    c.releaseOutputBuffer(o, true)
                    posUs = pts
                }
            }
        } catch (e: Exception) {
            log("[CLIPS] playback failed: ${e.javaClass.simpleName} ${e.message ?: ""}")
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { ex?.release() } catch (_: Exception) {}
            if (layer) pipe?.closeCameraLayer()
            active = false; paused = false
            worker = null
            log("[CLIPS] playback off — back to Android Auto")
            onChange?.invoke()
        }
    }
}

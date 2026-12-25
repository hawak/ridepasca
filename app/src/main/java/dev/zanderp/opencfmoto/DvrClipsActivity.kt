// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.io.File

/**
 * 3.0-voge-cam · the Voge DVR's recorded clips, listed on the phone ([DvrClips]); a tap copies the clip
 * (front or rear) to the phone and plays it on the dash ([DvrPlayback]).
 */
class DvrClipsActivity : AppCompatActivity() {
    private lateinit var list: ListView
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var cancel: MaterialButton
    private lateinit var tabNormal: MaterialButton
    private lateinit var tabEvent: MaterialButton
    private var event = false
    private var clips: List<DvrClips.Clip> = emptyList()
    private var loading = false

    private val dp get() = resources.displayMetrics.density

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = getString(R.string.dvr_clips_title)
        val pad = (16 * dp).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, 0) }

        val tabs = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun tabButton(text: Int, onClick: () -> Unit) = MaterialButton(this).apply {
            setText(text); setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = (8 * dp).toInt() }
        }
        tabNormal = tabButton(R.string.dvr_clips_normal) { if (event) { event = false; load() } }
        tabEvent = tabButton(R.string.dvr_clips_event) { if (!event) { event = true; load() } }
        val refresh = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(R.string.dvr_clips_refresh); setOnClickListener { load() }
        }
        tabs.addView(tabNormal); tabs.addView(tabEvent); tabs.addView(refresh)
        root.addView(tabs)

        status = TextView(this).apply { setPadding(0, (8 * dp).toInt(), 0, (4 * dp).toInt()) }
        root.addView(status)
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000; layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        cancel = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
            setText(android.R.string.cancel); setOnClickListener { DvrClips.cancel() }
        }
        bar.addView(progress); bar.addView(cancel)
        root.addView(bar)

        list = ListView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            setOnItemClickListener { _, _, pos, _ -> clips.getOrNull(pos)?.let { choose(it) } }
        }
        root.addView(list)
        setContentView(root)
        showProgress(DvrClips.current)
        load()
    }

    override fun onResume() {
        super.onResume()
        DvrClips.onProgress = { p -> runOnUiThread { showProgress(p); if (p == null) { render(); status.text = getString(R.string.dvr_clips_count, clips.size, DvrLive.host(this)) } } }
        DvrPlayback.onChange = { runOnUiThread { render() } }
    }

    override fun onPause() {
        DvrClips.onProgress = null
        DvrPlayback.onChange = null
        super.onPause()
    }

    private fun showProgress(p: DvrClips.Progress?) {
        val on = p != null
        progress.visibility = if (on) View.VISIBLE else View.GONE
        cancel.visibility = if (on) View.VISIBLE else View.GONE
        if (p == null) return
        val pct = if (p.total > 0) (p.done * 1000 / p.total).toInt() else 0
        progress.progress = pct
        val left = if (p.total > 0 && p.bytesPerSec > 0) ((p.total - p.done) / p.bytesPerSec).toInt() else -1
        status.text = getString(
            R.string.dvr_clips_downloading,
            label(p.clip, p.rear), p.done / 1_000_000.0, p.total.coerceAtLeast(0) / 1_000_000.0,
            p.bytesPerSec / 1_000_000.0, if (left >= 0) "%d:%02d".format(left / 60, left % 60) else "?",
        )
    }

    private fun tabsLook() {
        tabNormal.isEnabled = event; tabEvent.isEnabled = !event
    }

    private fun load() {
        if (loading) return
        loading = true
        tabsLook()
        status.setText(R.string.dvr_clips_loading)
        clips = emptyList(); render()
        val ev = event
        Thread({
            val result = try { Result.success(DvrClips.list(this, ev)) } catch (e: Exception) { Result.failure(e) }
            runOnUiThread {
                loading = false
                if (isFinishing) return@runOnUiThread
                result.onSuccess { clips = it; status.text = getString(R.string.dvr_clips_count, it.size, DvrLive.host(this)) }
                    .onFailure {
                        status.text = if (it.message == "HTTP") getString(R.string.dvr_clips_http_error)
                        else getString(R.string.dvr_clips_unreachable, DvrLive.host(this), it.message ?: it.javaClass.simpleName)
                    }
                showProgress(DvrClips.current)
                render()
            }
        }, "dvr-list").start()
    }

    /** "17/12 10:00:40" from the DVR's "2026-12-17 10:00:40". */
    private fun shortTime(t: String): String {
        val m = Regex("(\\d{4})-(\\d{2})-(\\d{2}) (\\d{2}:\\d{2}:\\d{2})").find(t) ?: return t
        return "${m.groupValues[3]}/${m.groupValues[2]} ${m.groupValues[4]}"
    }

    private fun label(c: DvrClips.Clip, rear: Boolean): String =
        getString(if (rear) R.string.dvr_cam_label_rear else R.string.dvr_cam_label_front) + " " + shortTime(c.time).substringBeforeLast(':')

    private fun render() {
        val rows = clips.map { c ->
            val f = DvrClips.local(this, c, false).exists()
            val r = DvrClips.local(this, c, true).exists()
            val have = listOfNotNull(
                getString(R.string.dvr_cam_label_front).takeIf { f }, getString(R.string.dvr_cam_label_rear).takeIf { r },
            )
            val secs = c.seconds.toInt()
            val sub = "%d:%02d · %.0f MB".format(secs / 60, secs % 60, c.size / 1_000_000.0) +
                if (have.isNotEmpty()) " · " + getString(R.string.dvr_clips_on_phone, have.joinToString(" + ")) else ""
            shortTime(c.time) to sub
        }
        list.adapter = object : ArrayAdapter<Pair<String, String>>(this, android.R.layout.simple_list_item_2, android.R.id.text1, rows) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent)
                v.findViewById<TextView>(android.R.id.text1).text = rows[position].first
                v.findViewById<TextView>(android.R.id.text2).text = rows[position].second
                return v
            }
        }
    }

    private fun choose(c: DvrClips.Clip) {
        val haveF = DvrClips.local(this, c, false).exists()
        val haveR = DvrClips.local(this, c, true).exists()
        val mins = maxOf(1, Math.round(c.size / 650_000.0 / 60).toInt())
        val items = arrayListOf(
            getString(if (haveF) R.string.dvr_clips_play_front else R.string.dvr_clips_get_front, mins),
            getString(if (haveR) R.string.dvr_clips_play_rear else R.string.dvr_clips_get_rear),
        )
        if (haveF || haveR) items += getString(R.string.dvr_clips_delete)
        MaterialAlertDialogBuilder(this)
            .setTitle(shortTime(c.time))
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> getAndPlay(c, false)
                    1 -> getAndPlay(c, true)
                    2 -> { DvrClips.local(this, c, false).delete(); DvrClips.local(this, c, true).delete(); render() }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun getAndPlay(c: DvrClips.Clip, rear: Boolean) {
        val f = DvrClips.local(this, c, rear)
        if (f.exists()) { playOnDash(c, rear, f); return }
        val ok = DvrClips.download(this, c, rear) { file, err ->
            runOnUiThread {
                if (file != null) {
                    if (!isFinishing) render()
                    playOnDash(c, rear, file)
                } else if (err != null) {
                    Toast.makeText(applicationContext, getString(R.string.dvr_clips_download_failed, err), Toast.LENGTH_LONG).show()
                }
            }
        }
        if (!ok) Toast.makeText(this, R.string.dvr_clips_busy, Toast.LENGTH_SHORT).show()
    }

    private fun playOnDash(c: DvrClips.Clip, rear: Boolean, f: File) {
        val msg = when (DvrPlayback.play(this, f, label(c, rear), rear)) {
            DvrPlayback.Result.OK -> R.string.dvr_clips_playing
            DvrPlayback.Result.NO_DASH -> R.string.dvr_clips_saved_no_dash
            DvrPlayback.Result.MOVING -> R.string.dvr_clips_moving
            DvrPlayback.Result.BAD_FILE -> R.string.dvr_clips_bad_file
        }
        Toast.makeText(applicationContext, msg, Toast.LENGTH_LONG).show()
    }
}

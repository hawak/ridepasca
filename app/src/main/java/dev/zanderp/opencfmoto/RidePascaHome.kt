// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RidePasca (from RideScreen AA / OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import android.app.Activity
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat

/**
 * RidePasca's Home: the RideScreen Home stays the engine (Connect, permissions, QR scan, Wi-Fi Direct and
 * its status card all live in MainActivity), but everything that isn't for the Voge is moved into a hidden
 * holder, so code that shows those views again can't bring them back. In their place: four tiles.
 *
 * Kept: bike photo / name, status card, Dashboard card, Connect button.
 * Hidden: keyless-box cards, Husqvarna banner, group ride, live section (map, parking, pad), "More" row,
 * tips, logs panel, bottom tab bar (Trips / Bike).
 */
object RidePascaHome {
    private val HIDE = intArrayOf(
        R.id.pke_card, R.id.pke_actions_card, R.id.hus_banner, R.id.group_home_card,
        R.id.live_section, R.id.btn_parked, R.id.btn_aa_stop, R.id.btn_toggle_log,
        R.id.tips_panel, R.id.log_panel,
    )

    fun apply(a: Activity, onHelp: () -> Unit) {
        val dash = a.findViewById<View>(R.id.dash_card) ?: return
        val column = dash.parent as? LinearLayout ?: return
        val hidden = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        fun bury(v: View?) {
            if (v == null || v.parent == null) return
            (v.parent as ViewGroup).removeView(v)
            hidden.addView(v)
        }
        HIDE.forEach { bury(a.findViewById(it)) }
        // "More" title and the row of buttons after it (it has no id).
        a.findViewById<View>(R.id.more_title)?.let { title ->
            val p = title.parent as ViewGroup
            val next = p.getChildAt(p.indexOfChild(title) + 1)
            bury(title); bury(next)
        }
        column.addView(hidden)
        a.findViewById<View>(R.id.bottom_nav)?.visibility = View.GONE

        val at = column.indexOfChild(dash) + 1
        column.addView(tiles(a, onHelp), at)
    }

    private fun tiles(a: Activity, onHelp: () -> Unit): View {
        val dp = a.resources.displayMetrics.density
        val grid = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = (12 * dp).toInt() }
        }
        fun tile(icon: String, title: Int, sub: Int, onClick: () -> Unit) = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
            val pad = (14 * dp).toInt()
            setPadding(pad, pad, pad, pad)
            minimumHeight = (112 * dp).toInt()
            background = GradientDrawable().apply {
                cornerRadius = 16 * dp
                setColor(RideColors.of(a, R.color.surface))
            }
            isClickable = true; isFocusable = true
            foreground = ContextCompat.getDrawable(a, android.R.drawable.list_selector_background)
            setOnClickListener { onClick() }
            addView(TextView(a).apply { text = icon; textSize = 26f })
            addView(TextView(a).apply {
                setText(title); textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(RideColors.of(a, R.color.text_primary))
                setPadding(0, (6 * dp).toInt(), 0, 0)
            })
            addView(TextView(a).apply {
                setText(sub); textSize = 12f
                setTextColor(RideColors.of(a, R.color.text_secondary))
            })
        }
        fun row(vararg t: View) = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = (10 * dp).toInt() }
            t.forEachIndexed { i, v ->
                addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (i > 0) marginStart = (10 * dp).toInt()
                })
            }
        }
        grid.addView(camCard(a), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { bottomMargin = (10 * dp).toInt() })
        grid.addView(row(
            tile("🎥", R.string.rp_tile_dashcam, R.string.rp_tile_dashcam_sub) { DvrMenu.show(a) },
            // The on-screen pad ("Vista del cruscotto"): drives Android Auto from the phone with no remote.
            tile("🕹️", R.string.rp_tile_pad, R.string.rp_tile_pad_sub) { HudViewActivity.start(a, openControls = true) },
        ))
        grid.addView(row(
            tile("🎮", R.string.rp_tile_remote, R.string.rp_tile_remote_sub) {
                a.startActivity(Intent(a, ControlsActivity::class.java).putExtra(SettingsSection.EXTRA, SettingsSection.HANDLEBAR.key))
            },
            tile("⚙️", R.string.rp_tile_settings, R.string.rp_tile_settings_sub) {
                a.startActivity(Intent(a, SettingsHubActivity::class.java))
            },
        ))
        grid.addView(row(
            tile("❓", R.string.rp_tile_help, R.string.rp_tile_help_sub) { onHelp() },
        ))
        return grid
    }

    /**
     * 24 Dec 2026 (rider's idea): one card for the dash cam. The switch says whether RidePasca should use
     * the cameras at all (off = grey, nothing is tried). On, it shows whether the phone is on the dash cam's
     * Wi-Fi; if not, a tap opens Android's Wi-Fi panel, which makes the phone look for it and join it.
     */
    private fun camCard(a: Activity): View {
        val dp = a.resources.displayMetrics.density
        val pad = (14 * dp).toInt()
        val title = TextView(a).apply {
            setText(R.string.rp_cam_title); textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(RideColors.of(a, R.color.text_primary))
        }
        val sub = TextView(a).apply { textSize = 12f }
        val sw = android.widget.Switch(a)
        val textCol = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL
            addView(title); addView(sub)
        }
        val card = LinearLayout(a).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                cornerRadius = 16 * dp
                setColor(RideColors.of(a, R.color.surface))
            }
            isClickable = true; isFocusable = true
            foreground = ContextCompat.getDrawable(a, android.R.drawable.list_selector_background)
            addView(TextView(a).apply { text = "📷"; textSize = 26f; setPadding(0, 0, pad, 0) })
            addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(sw)
        }
        fun refresh() {
            val st = DvrWifi.status(a)
            sw.setOnCheckedChangeListener(null)
            sw.isChecked = st != DvrWifi.Status.OFF
            sw.setOnCheckedChangeListener { _, on -> DvrWifi.setEnabled(a, on) }
            sub.setText(when (st) {
                DvrWifi.Status.OFF -> R.string.rp_cam_off
                DvrWifi.Status.IDLE -> R.string.rp_cam_idle
                DvrWifi.Status.SEARCHING -> R.string.rp_cam_searching
                DvrWifi.Status.CONNECTED -> R.string.rp_cam_connected
            })
            sub.setTextColor(when (st) {
                DvrWifi.Status.CONNECTED -> 0xFF2E7D32.toInt()
                DvrWifi.Status.SEARCHING -> 0xFFE65100.toInt()
                else -> RideColors.of(a, R.color.text_secondary)
            })
            card.alpha = if (st == DvrWifi.Status.OFF) 0.5f else 1f
        }
        card.setOnClickListener {
            when (DvrWifi.status(a)) {
                DvrWifi.Status.OFF -> DvrWifi.setEnabled(a, true)
                DvrWifi.Status.SEARCHING -> DvrWifi.openWifiPanel(a)
                else -> {}
            }
        }
        val ref = java.lang.ref.WeakReference(card)
        DvrWifi.onChange = { if (ref.get()?.isAttachedToWindow == true) refresh() }
        card.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) { refresh() }
            override fun onViewDetachedFromWindow(v: View) {}
        })
        refresh()
        return card
    }
}

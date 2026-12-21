// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RidePasca (from OpenCfMoto). Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import android.app.Activity
import android.graphics.Color
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * Hidden test menu: 7 quick taps on the version line (About screen) open it. It switches the
 * dash + DVR simulators on a PC (scripts/fake_voge_dash.py, fake_voge_dvr.py) on or off in the
 * normal app, so no special build has to be installed to test with them. While it's on the home
 * shows a red SIMULATORE badge, so it can't be left on by mistake before a ride.
 */
object SimulatorMenu {
    private const val TAPS = 7
    private const val MAX_GAP_MS = 1500L

    /** Make [v] open the menu after [TAPS] taps, at most [MAX_GAP_MS] apart. */
    fun armSecretTaps(a: Activity, v: View, onChange: () -> Unit = {}) {
        var count = 0
        var last = 0L
        v.setOnClickListener {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - last > MAX_GAP_MS) count = 0
            last = now
            if (++count >= TAPS) { count = 0; show(a, onChange) }
        }
    }

    fun show(a: Activity, onChange: () -> Unit = {}) {
        val input = EditText(a).apply {
            hint = "192.168.1.50"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setText(SimulatorTarget.ip(a) ?: SimulatorTarget.lastIp(a).orEmpty())
        }
        val pad = (20 * a.resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(a).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        val phone = SimulatorTarget.phoneWifiIp(a)?.hostAddress ?: "—"
        MaterialAlertDialogBuilder(a)
            .setTitle(R.string.simulator_menu_title)
            .setMessage(a.getString(R.string.simulator_menu_message, phone))
            .setView(box)
            .setPositiveButton(R.string.simulator_use) { _, _ ->
                val text = input.text.toString().trim()
                if (!SimulatorTarget.isValidIp(text)) {
                    Toast.makeText(a, R.string.simulator_bad_ip, Toast.LENGTH_SHORT).show()
                } else {
                    SimulatorTarget.set(a, text)
                    LogBus.log("[SIM] hidden menu: simulator ON at $text (dash + DVR)")
                    Toast.makeText(a, R.string.simulator_menu_on_toast, Toast.LENGTH_SHORT).show()
                }
                onChange()
            }
            .setNeutralButton(R.string.simulator_off) { _, _ ->
                SimulatorTarget.set(a, null)
                LogBus.log("[SIM] hidden menu: simulator OFF — real bike and DVR again")
                Toast.makeText(a, R.string.simulator_menu_off_toast, Toast.LENGTH_SHORT).show()
                onChange()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Home badge under the logo: red "SIMULATORE" while on, hidden otherwise. */
    fun refreshBadge(a: Activity, badge: TextView?) {
        badge ?: return
        if (SimulatorTarget.ip(a) != null) {
            badge.text = a.getString(R.string.simulator_badge, SimulatorTarget.ip(a))
            badge.setTextColor(Color.rgb(0xF0, 0x44, 0x38))
            badge.visibility = View.VISIBLE
        } else {
            badge.visibility = View.GONE
        }
    }
}

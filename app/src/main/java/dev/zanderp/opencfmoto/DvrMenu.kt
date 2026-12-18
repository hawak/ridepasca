// SPDX-License-Identifier: AGPL-3.0-or-later
// Part of RidePasca (from RideScreen AA / OpenCfMoto). Free software under the GNU AGPL v3 or later.
package dev.zanderp.opencfmoto

import android.app.Activity
import android.content.Intent
import android.widget.EditText
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder

/**
 * RidePasca · the dash cam menu (live front / rear, off, recorded clips; DVR address in test builds),
 * shared by the Home tile and the Controls button.
 */
object DvrMenu {
    fun show(a: Activity, done: () -> Unit = {}) {
        val items = arrayListOf(
            a.getString(R.string.dvr_cam_front), a.getString(R.string.dvr_cam_rear),
            a.getString(R.string.dvr_cam_off), a.getString(R.string.dvr_cam_clips),
        )
        if (BuildConfig.DEBUG) items += a.getString(R.string.dvr_cam_host, DvrLive.host(a))
        MaterialAlertDialogBuilder(a)
            .setTitle(R.string.dvr_cam_title)
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0, 1 -> if (!DvrLive.show(a, if (which == 0) DvrLive.Cam.FRONT else DvrLive.Cam.REAR))
                        Toast.makeText(a, R.string.dvr_cam_needs_aa, Toast.LENGTH_LONG).show()
                        else Toast.makeText(a, R.string.dvr_cam_keys_hint, Toast.LENGTH_LONG).show()
                    2 -> { DvrLive.stop(); DvrPlayback.stop() }
                    3 -> a.startActivity(Intent(a, DvrClipsActivity::class.java))
                    4 -> askHost(a)
                }
                done()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Debug: point the app at a PC running scripts/fake_voge_dvr.py instead of the DVR. */
    private fun askHost(a: Activity) {
        val input = EditText(a).apply {
            hint = DvrLive.DEFAULT_HOST
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setText(DvrLive.host(a))
        }
        val pad = (20 * a.resources.displayMetrics.density).toInt()
        val box = android.widget.FrameLayout(a).apply { setPadding(pad, pad / 2, pad, 0); addView(input) }
        MaterialAlertDialogBuilder(a)
            .setTitle(R.string.dvr_cam_host_title)
            .setMessage(R.string.dvr_cam_host_message)
            .setView(box)
            .setPositiveButton(R.string.simulator_use) { _, _ ->
                val text = input.text.toString().trim()
                if (!SimulatorTarget.isValidIp(text)) Toast.makeText(a, R.string.simulator_bad_ip, Toast.LENGTH_SHORT).show()
                else { DvrLive.setHost(a, text); LogBus.log("[CAM] DVR address → $text") }
            }
            .setNeutralButton(R.string.dvr_cam_host_reset) { _, _ -> DvrLive.setHost(a, null); LogBus.log("[CAM] DVR address → ${DvrLive.DEFAULT_HOST}") }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}

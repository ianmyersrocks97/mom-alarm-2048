package com.mominc.alarm2048.extra

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** Shared by the NFC / QR / motion screens. Extras: "occId" (verify; absent = enroll). The 2048 board and emergency stop are untouched; Close always works. */
object ExtraProof {
  const val OCC = "occId"; const val STEPS = "steps"
  fun intent(c: Context, cls: Class<*>, occId: String?, steps: Int = 0) =
    Intent(c, cls).putExtra(OCC, occId).putExtra(STEPS, steps).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

  fun enrolled(c: Context, kind: String) = ExtrasStore.get(c, "enroll.$kind")
  /** Read-and-clear the last enrolled hash (web adapter stores it as challenge.nfc / challenge.code). */
  fun takeEnrolled(c: Context, kind: String): String? = enrolled(c, kind).also { ExtrasStore.put(c, "enroll.$kind", null) }

  /** Enroll (occId == null) or verify. Returns a short status line for the screen and whether the screen is done. */
  fun submit(a: Activity, kind: String, proof: String): Pair<String, Boolean> {
    val occ = a.intent.getStringExtra(OCC)
    if (occ == null) { ExtrasStore.put(a, "enroll.$kind", proof); a.setResult(Activity.RESULT_OK); return "Saved" to true }
    val h = Extras.host ?: return "Unavailable right now" to false
    val ok = try { h.checkIn(a, occ, kind, proof) } catch (_: Throwable) { false }
    return if (ok) { a.setResult(Activity.RESULT_OK); "Checked in" to true } else "That doesn't match" to false
  }

  /** Plain layout: title, status, optional preview view, Close. Programmatic so this lane needs no layout file. */
  fun layout(a: Activity, title: String, preview: android.view.View? = null): Pair<LinearLayout, TextView> {
    val d = a.resources.displayMetrics.density
    val root = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding((16 * d).toInt(), (24 * d).toInt(), (16 * d).toInt(), (16 * d).toInt()) }
    root.addView(TextView(a).apply { text = title; textSize = 20f })
    val status = TextView(a).apply { textSize = 16f; setPadding(0, (8 * d).toInt(), 0, (8 * d).toInt()) }
    root.addView(status)
    if (preview != null) root.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    root.addView(Button(a).apply { text = "Close"; setOnClickListener { a.finish() } },
      LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.BOTTOM })
    return root to status
  }
}

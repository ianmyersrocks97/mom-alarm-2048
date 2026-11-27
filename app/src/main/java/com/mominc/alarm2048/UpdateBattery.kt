package com.mominc.alarm2048

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.view.View

/**
 * Centre-screen update battery (Ian's rule: every app update shows as a centred battery). Mirrors the site's tv/game-loader.js card:
 * dark card, gold rim, cream battery that fills red -> amber -> green with the percent in big digits; red rim + "tap to close" on failure.
 * While downloading it never takes touches (the alarm UI under it stays usable).
 */
class UpdateBattery(ctx: Context) : View(ctx) {
  private val d = resources.displayMetrics.density
  private val p = Paint(Paint.ANTI_ALIAS_FLAG)
  private val clip = Path()
  private var pct = 0
  private var err: String? = null
  var title = "Updating MOM's: 2048 Reminder"

  init { visibility = GONE }

  fun show(percent: Int) {
    val was = err; err = null; pct = percent.coerceIn(0, 100)
    setOnClickListener(null); isClickable = false
    contentDescription = "$title $pct%"; visibility = VISIBLE
    if (was != null) requestLayout(); invalidate()
  }
  fun fail(message: String) {
    err = message; pct = 0; contentDescription = "$message. Tap to close."
    setOnClickListener { hide() }; visibility = VISIBLE; requestLayout(); invalidate()
  }
  fun hide() { visibility = GONE }

  override fun onMeasure(w: Int, h: Int) = setMeasuredDimension((280 * d).toInt(), ((if (err != null) 172 else 150) * d).toInt())

  override fun onDraw(c: Canvas) {
    val w = width.toFloat(); val h = height.toFloat(); val cream = 0xFFFFF9E6.toInt(); val edge = if (err != null) 0xFFFF4B4B.toInt() else cream
    p.clearShadowLayer(); p.style = Paint.Style.FILL; p.color = 0xFF171329.toInt(); c.drawRoundRect(0f, 0f, w, h, 18 * d, 18 * d, p)
    p.style = Paint.Style.STROKE; p.strokeWidth = 2 * d; p.color = 0xFFF4C94E.toInt(); c.drawRoundRect(d, d, w - d, h - d, 17 * d, 17 * d, p)
    p.style = Paint.Style.FILL; p.color = cream; p.textAlign = Paint.Align.CENTER; p.typeface = Typeface.DEFAULT_BOLD; p.textSize = 13 * d
    c.drawText(title, w / 2, 30 * d, p)
    // battery: 132 x 60 body + 8 x 24 nub, centred
    val bw = 132 * d; val bh = 60 * d; val bx = (w - bw - 7 * d) / 2; val by = 46 * d
    p.color = 0xFF0D0A1A.toInt(); c.drawRoundRect(bx, by, bx + bw, by + bh, 14 * d, 14 * d, p)
    c.save(); clip.reset(); clip.addRoundRect(bx + 4 * d, by + 4 * d, bx + bw - 4 * d, by + bh - 4 * d, 10 * d, 10 * d, Path.Direction.CW); c.clipPath(clip)
    p.color = Color.HSVToColor(floatArrayOf(pct * 1.2f, .82f, .93f))   // = the site's hsl(p*1.2, 85%, 55%)
    c.drawRect(bx, by, bx + bw * pct / 100f, by + bh, p); c.restore()
    p.style = Paint.Style.STROKE; p.strokeWidth = 4 * d; p.color = edge; c.drawRoundRect(bx + 2 * d, by + 2 * d, bx + bw - 2 * d, by + bh - 2 * d, 12 * d, 12 * d, p)
    p.style = Paint.Style.FILL; c.drawRoundRect(bx + bw - d, by + 18 * d, bx + bw + 7 * d, by + 42 * d, 5 * d, 5 * d, p)
    if (err == null) {
      p.textSize = 26 * d; p.color = 0xFF171329.toInt(); p.setShadowLayer(6 * d, 0f, 0f, cream)
      c.drawText("$pct%", bx + bw / 2, by + bh / 2 + 9 * d, p); p.clearShadowLayer()
    }
    p.typeface = Typeface.DEFAULT; p.textSize = 12 * d; p.color = cream
    c.drawText(if (err != null) "Update failed" else if (pct >= 100) "Installing…" else "Downloading the new version…", w / 2, by + bh + 26 * d, p)
    if (err != null) { p.color = 0xFFFF8A8A.toInt(); c.drawText("Tap to close", w / 2, by + bh + 46 * d, p) }
  }
}

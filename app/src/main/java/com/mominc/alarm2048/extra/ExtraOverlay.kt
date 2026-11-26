package com.mominc.alarm2048.extra

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView

/** Optional floating MOM: only while an occurrence is active, only if enabled AND the overlay grant is held. Tap opens the board. Lives as long as the process. */
object ExtraOverlay {
  private val main = Handler(Looper.getMainLooper())
  private var view: ImageView? = null

  fun enabled(c: Context) = ExtrasStore.flag(c, "overlay.on")
  fun granted(c: Context) = Settings.canDrawOverlays(c)

  fun show(c: Context, stage: Int) {
    val app = c.applicationContext
    if (!enabled(app) || !granted(app)) return
    main.post {
      try {
        val face = app.resources.getIdentifier("stage_face_${stage.coerceIn(1, 4)}", "drawable", app.packageName)
        val v = view ?: ImageView(app).also { iv ->
          val d = (56 * app.resources.displayMetrics.density).toInt()
          iv.contentDescription = "MOM, open the board"
          iv.setOnClickListener { hostCall { h -> h.openApp(app, h.active(app)?.occId); true } }
          val lp = WindowManager.LayoutParams(d, d, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT)
          lp.gravity = Gravity.TOP or Gravity.END; lp.x = d / 4; lp.y = d * 2
          app.getSystemService(WindowManager::class.java).addView(iv, lp)
          view = iv
        }
        v.setImageResource(face)
      } catch (_: Throwable) { view = null }
    }
  }

  fun hide(c: Context) {
    val app = c.applicationContext
    main.post { try { view?.let { app.getSystemService(WindowManager::class.java).removeView(it) } } catch (_: Throwable) {}; view = null }
  }
}

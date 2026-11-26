package com.mominc.alarm2048.extra

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.text.format.DateFormat
import android.widget.RemoteViews
import com.mominc.alarm2048.R
import java.time.ZoneId

/** Home-screen widget: stage face + next due digits. No reminder text. Tap = ExtraOpenActivity -> host.openApp. */
class ExtraWidget : AppWidgetProvider() {
  override fun onUpdate(c: Context, m: AppWidgetManager, ids: IntArray) = refresh(c)

  companion object {
    fun refresh(c: Context) {
      try {
        val m = AppWidgetManager.getInstance(c)
        val ids = m.getAppWidgetIds(ComponentName(c, ExtraWidget::class.java))
        if (ids.isEmpty()) return
        val f = FaceModel.read(Extras.host, c, ZoneId.systemDefault(), DateFormat.is24HourFormat(c))
        val v = RemoteViews(c.packageName, R.layout.extra_widget)
        val face = c.resources.getIdentifier("stage_face_${f?.stage ?: 1}", "drawable", c.packageName)
        v.setImageViewResource(R.id.extra_face, face)
        v.setTextViewText(R.id.extra_time, f?.time ?: "--:--")
        v.setContentDescription(R.id.extra_root, if (f == null) "MOM's 2048 Reminder" else WidgetText.describe(f.time, f.stage, f.active))
        v.setOnClickPendingIntent(R.id.extra_root, PendingIntent.getActivity(c, 7001, ExtraOpenActivity.intent(c, ExtraOpenActivity.OPEN), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        m.updateAppWidget(ids, v)
      } catch (_: Throwable) {}
    }
  }
}

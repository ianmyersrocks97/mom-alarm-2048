package com.mominc.alarm2048.extra

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.text.format.DateFormat
import java.time.ZoneId

/** Quick Settings tile: ACTIVE while an occurrence is running, label = stage or next time digits. Tap opens the app only. */
class ExtraTileService : TileService() {
  override fun onTileAdded() { ExtrasStore.setFlag(this, "tile.added", true); sync() }
  override fun onTileRemoved() { ExtrasStore.setFlag(this, "tile.added", false) }
  override fun onStartListening() { ExtrasStore.setFlag(this, "tile.added", true); sync() }

  private fun sync() {
    val t = qsTile ?: return
    val f = FaceModel.read(Extras.host, this, ZoneId.systemDefault(), DateFormat.is24HourFormat(this))
    t.state = if (f?.active == true) Tile.STATE_ACTIVE else if (f != null) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE
    t.label = when { f == null -> "MOM's 2048"; f.active -> "Stage ${f.stage}"; else -> f.time }
    t.updateTile()
  }

  @Suppress("DEPRECATION")
  override fun onClick() {
    val i = ExtraOpenActivity.intent(this, ExtraOpenActivity.OPEN)
    if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(PendingIntent.getActivity(this, 7002, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    else startActivityAndCollapse(i)
  }

  companion object { fun refresh(c: Context) { try { requestListeningState(c, ComponentName(c, ExtraTileService::class.java)) } catch (_: Throwable) {} } }
}

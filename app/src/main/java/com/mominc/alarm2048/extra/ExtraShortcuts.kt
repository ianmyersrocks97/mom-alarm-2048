package com.mominc.alarm2048.extra

import android.content.Context
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import com.mominc.alarm2048.R

/**
 * Launcher shortcuts. Published dynamically (static XML needs a meta-data tag on the launcher alias, which is outside this lane's manifest block).
 * Quick 10/30/60 call host.createQuick on tap; a null answer (no confirmed profile) hides them again.
 */
object ExtraShortcuts {
  private val QUICK = listOf(10, 30, 60)

  fun refresh(c: Context) {
    try {
      val sm = c.getSystemService(ShortcutManager::class.java) ?: return
      if (Extras.host == null) { sm.removeAllDynamicShortcuts(); return }
      fun s(id: String, label: String, i: android.content.Intent) = ShortcutInfo.Builder(c, id).setShortLabel(label).setIcon(Icon.createWithResource(c, R.drawable.stage_face_1)).setIntent(i).build()
      val list = mutableListOf(
        s("extra_new", c.getString(R.string.extra_sc_new), ExtraOpenActivity.intent(c, ExtraOpenActivity.OPEN)),
        s("extra_board", c.getString(R.string.extra_sc_board), ExtraOpenActivity.intent(c, ExtraOpenActivity.BOARD)))
      if (!ExtrasStore.flag(c, "quick.hidden")) QUICK.forEach { list += s("extra_q$it", c.getString(R.string.extra_sc_quick, it), ExtraOpenActivity.intent(c, ExtraOpenActivity.QUICK, it)) }
      sm.dynamicShortcuts = list.take(sm.maxShortcutCountPerActivity)
    } catch (_: Throwable) {}
  }

  fun hideQuick(c: Context) {
    ExtrasStore.setFlag(c, "quick.hidden", true)
    try { c.getSystemService(ShortcutManager::class.java)?.removeDynamicShortcuts(QUICK.map { "extra_q$it" }) } catch (_: Throwable) {}
  }

  /** Call after the person confirms a profile so quick shortcuts can come back. */
  fun showQuick(c: Context) { ExtrasStore.setFlag(c, "quick.hidden", false); refresh(c) }
}

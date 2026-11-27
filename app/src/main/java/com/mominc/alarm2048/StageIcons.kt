package com.mominc.alarm2048

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager

/**
 * The launcher icon follows the app-wide stage. There are four activity-alias launcher entries (the manifest enables only ".MainActivity",
 * the 0.2.0 component name, by default); exactly one is enabled at a time and a switch happens only when the wanted stage differs from what is enabled.
 */
object StageIcons {
  val ALIASES = arrayOf("MainActivity", "LauncherStage2", "LauncherStage3", "LauncherStage4")

  /** Pure plan: (alias index, enable?) steps to make exactly [stage] enabled. Enable first so there is never zero launcher entries. Empty = already right. */
  fun plan(enabled: List<Boolean>, stage: Int): List<Pair<Int, Boolean>> {
    if (enabled.indices.all { enabled[it] == (it == stage) }) return emptyList()
    return listOf(stage to true) + enabled.indices.filter { it != stage && enabled[it] }.map { it to false }
  }

  /** True while the app's screen is visible. Swapping the launcher alias then closes a task opened from the launcher icon (it kicked a
   *  mid-game player to the home screen at each escalation), so the swap waits for onStop. */
  @Volatile var visible = false
  @Volatile private var deferred = -1

  fun sync(c: Context, stage: Int) { if (visible) deferred = stage else apply(c, stage) }

  /** Called from onStop: applies the last stage seen while the screen was up. */
  fun flush(c: Context) { val s = deferred; deferred = -1; if (s >= 0) apply(c, s) }

  private fun apply(c: Context, stage: Int) {
    val pm = c.packageManager
    fun cn(i: Int) = ComponentName(c.packageName, "${c.packageName}.${ALIASES[i]}")
    val enabled = ALIASES.indices.map {
      pm.getComponentEnabledSetting(cn(it)).let { s -> s == PackageManager.COMPONENT_ENABLED_STATE_ENABLED || (s == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT && it == 0) }
    }
    for ((i, on) in plan(enabled, stage.coerceIn(0, 3))) {
      pm.setComponentEnabledSetting(cn(i), if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP)
    }
  }
}

package com.mominc.alarm2048.extra

import android.content.Context

data class NextInfo(val reminderId: String, val dueAt: Long)                       // no title: widget/tile show digits + face only
data class ActiveInfo(val occId: String, val reminderId: String, val stage: Int, val dueAt: Long)   // global highest stage (1..4)
data class Challenge(val kind: String, val code: String?, val nfc: String?, val steps: Int)

interface ExtrasHost {
  fun next(ctx: Context): NextInfo?
  fun active(ctx: Context): ActiveInfo?
  fun challengeFor(ctx: Context, occId: String): Challenge?
  /** Optional proof exit. Accepted only if that occurrence's reminder selected this kind and the proof matches; ends it with outcome "checkin". */
  fun checkIn(ctx: Context, occId: String, kind: String, proof: String): Boolean
  fun openApp(ctx: Context, occId: String?)
  /** Shortcut/tile quick reminder from the user's last confirmed profile; null when there is none (never arms without a confirmed sound). */
  fun createQuick(ctx: Context, minutesFromNow: Int): String?
}

object Extras {
  @Volatile var host: ExtrasHost? = null
}

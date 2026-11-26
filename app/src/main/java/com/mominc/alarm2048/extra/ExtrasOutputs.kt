package com.mominc.alarm2048.extra

import android.content.Context

/** The two calls A1's alarm session makes. Every adapter here is best effort and cannot throw into, delay, or replace ringing. */
object ExtrasOutputs {
  /** An occurrence entered [stage] (1..4). Refreshes widget/tile/overlay and fires the webhook once per (occId, stage). */
  fun onStage(ctx: Context, occId: String, stage: Int) {
    try {
      refresh(ctx)
      ExtraOverlay.show(ctx, stage)
      val key = "$occId:$stage"
      if (ExtrasStore.get(ctx, "webhook.sent") != key) {
        ExtrasStore.put(ctx, "webhook.sent", key)
        val due = hostCall { it.active(ctx)?.takeIf { a -> a.occId == occId }?.dueAt } ?: 0L
        ExtraWebhook.fire(ctx, occId, stage, due)
      }
    } catch (_: Throwable) {}
  }

  /** No active occurrence any more (ended or none): drop the overlay, refresh surfaces. */
  fun onIdle(ctx: Context) {
    try { ExtrasStore.put(ctx, "webhook.sent", null); ExtraOverlay.hide(ctx); refresh(ctx) } catch (_: Throwable) {}
  }

  /** Surfaces only (also call after reminders change so the widget's next time updates). */
  fun refresh(ctx: Context) { ExtraWidget.refresh(ctx); ExtraTileService.refresh(ctx); ExtraShortcuts.refresh(ctx) }
}

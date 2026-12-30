package com.mominc.alarm2048.extra

import java.nio.ByteBuffer

/** Owned by the one scanner executor. No ImageProxy or camera buffer is retained. */
internal class LumaPlane {
  var bytes = ByteArray(0)
    private set
  var width = 0
    private set
  var height = 0
    private set

  fun copy(
    source: ByteBuffer, rowStride: Int, pixelStride: Int, frameWidth: Int, frameHeight: Int,
    left: Int, top: Int, right: Int, bottom: Int, rotation: Int
  ): Boolean {
    if (left < 0 || top < 0 || right > frameWidth || bottom > frameHeight || left >= right || top >= bottom) return false
    val w = right - left
    val h = bottom - top
    if (rowStride <= 0 || pixelStride <= 0 || h > MAX_PIXELS / w || rotation !in 0..270 || rotation % 90 != 0) return false
    // Include crop origin, position and the last pixel (the last row may have no trailing padding).
    val column = (right - 1L) * pixelStride
    val last = source.position() + (bottom - 1L) * rowStride + column
    if (column >= rowStride || last >= source.limit()) return false
    if (bytes.size < w * h) bytes = ByteArray(w * h)
    width = if (rotation % 180 == 0) w else h
    height = if (rotation % 180 == 0) h else w
    val input = source.duplicate()
    val origin = input.position() + top * rowStride + left * pixelStride
    for (y in 0 until h) {
      val row = origin + y * rowStride
      if (pixelStride == 1 && rotation == 0) {
        input.position(row)
        input.get(bytes, y * w, w)
      } else {
        var dest = when (rotation) {
          0 -> y * w
          90 -> h - 1 - y
          180 -> (h - y) * w - 1
          else -> (w - 1) * h + y
        }
        val step = when (rotation) { 0 -> 1; 90 -> h; 180 -> -1; else -> -h }
        for (x in 0 until w) {
          bytes[dest] = input.get(row + x * pixelStride)
          dest += step
        }
      }
    }
    return true
  }

  private companion object { const val MAX_PIXELS = 4096 * 4096 }
}

/** An analyzer may queue one proof. Only its still-resumed generation can submit it. */
internal class ScanGate {
  private var current = 0L
  private var active = false
  private var pending = false
  var accepted = false
    private set

  @Synchronized fun open(permitted: Boolean): Long? {
    if (!permitted || active || accepted) return null
    active = true
    return ++current
  }
  @Synchronized fun close() { active = false; pending = false }
  @Synchronized fun canRead(epoch: Long) = active && epoch == current && !pending && !accepted
  @Synchronized fun queue(epoch: Long): Boolean {
    if (!canRead(epoch)) return false
    pending = true
    return true
  }
  @Synchronized fun deliver(epoch: Long, submit: () -> Boolean) {
    if (active && epoch == current && pending && !accepted) {
      try { accepted = submit() } finally { pending = false }
    }
  }
}

internal inline fun withScanFrame(close: () -> Unit, read: () -> Unit) {
  try { read() } finally { close() }
}

package com.mominc.alarm2048.extra

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class LumaPlaneTest {
  @Test fun cropIncludesBufferOffsetAndBothStrides() {
    val buf = ByteBuffer.allocateDirect(28)
    for (y in 0..2) for (x in 0..3) buf.put(3 + y * 9 + x * 2, (y * 10 + x).toByte())
    buf.position(3)
    val source = buf.asReadOnlyBuffer()
    val plane = LumaPlane()
    val rotations = listOf(
      byteArrayOf(11,12,13,21,22,23),
      byteArrayOf(21,11,22,12,23,13),
      byteArrayOf(23,22,21,13,12,11),
      byteArrayOf(13,23,12,22,11,21)
    )
    rotations.forEachIndexed { i, expected ->
      assertTrue(plane.copy(source, 9, 2, 4, 3, 1, 1, 4, 3, i * 90))
      assertEquals(if (i % 2 == 0) 3 else 2, plane.width)
      assertEquals(if (i % 2 == 0) 2 else 3, plane.height)
      assertArrayEquals(expected, plane.bytes)
      assertEquals(3, source.position())
    }
  }

  @Test fun rejectsBadGeometryBeforeAllocatingOrReading() {
    val plane = LumaPlane()
    val buf = ByteBuffer.allocate(12)
    fun copy(stride: Int = 4, pixel: Int = 1, left: Int = 0, bottom: Int = 3, rotation: Int = 0) =
      plane.copy(buf, stride, pixel, 4, 3, left, 0, 4, bottom, rotation)
    assertFalse(copy(stride = 3))
    assertFalse(copy(pixel = 0))
    assertFalse(copy(left = -1))
    assertFalse(copy(left = 4))
    assertFalse(copy(bottom = 4))
    assertFalse(copy(rotation = 45))
    assertFalse(copy(pixel = Int.MAX_VALUE, stride = Int.MAX_VALUE))
    val huge = Int.MAX_VALUE
    assertFalse(plane.copy(buf, huge, 1, huge, huge, 0, 0, huge, huge, 0))
    buf.limit(11)
    assertFalse(copy())
    assertEquals(0, plane.bytes.size)
  }

  @Test fun packedCopiesReuseOneArrayAndNeverReadFinalPadding() {
    val plane = LumaPlane()
    val buf = ByteBuffer.wrap(byteArrayOf(98,1,2,3,99,4,5,6))
    buf.position(1)
    assertTrue(plane.copy(buf,4,1,3,2,0,0,3,2,0))
    val original = plane.bytes
    assertArrayEquals(byteArrayOf(1,2,3,4,5,6),original)
    repeat(1000) {
      assertTrue(plane.copy(buf,4,1,3,2,0,0,3,2,0))
      assertSame(original, plane.bytes)
    }
    assertTrue(plane.copy(buf,4,1,3,2,1,0,3,1,0))
    assertSame(original, plane.bytes)
    assertArrayEquals(byteArrayOf(2,3), plane.bytes.copyOf(2))
    assertTrue(plane.copy(ByteBuffer.allocate(640*480),640,1,640,480,0,0,640,480,0))
    assertEquals(640*480,plane.bytes.size)
    assertNotSame(original, plane.bytes)
  }

  @Test fun everyFrameClosesExactlyOnce() {
    var closed = 0
    withScanFrame({ closed++ }) { return@withScanFrame }
    withScanFrame({ closed++ }) { }
    assertThrows(IllegalStateException::class.java) {
      withScanFrame({ closed++ }) { error("invalid input") }
    }
    assertEquals(3, closed)
  }
}

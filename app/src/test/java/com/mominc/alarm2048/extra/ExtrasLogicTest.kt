package com.mominc.alarm2048.extra

import android.content.Context
import android.content.ContextWrapper
import java.net.InetAddress
import java.time.ZoneId
import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test

class ExtrasLogicTest {
  @Test fun onlyOnePermittedForegroundScanCanSucceed() {
    val gate = ScanGate()
    assertNull(gate.open(false))
    val old = gate.open(true)!!
    assertNull(gate.open(true))
    assertTrue(gate.queue(old))
    gate.close()
    val resumed = gate.open(true)!!
    assertFalse(gate.queue(old))
    assertTrue(gate.queue(resumed))
    gate.deliver(old) { error("late result after quick reopen") }
    assertFalse(gate.queue(resumed))
    val enrolled = Enroll.qr("fixture")
    gate.deliver(resumed) { Enroll.same(enrolled, Enroll.qr("wrong")) }
    assertTrue(gate.canRead(resumed))
    assertTrue(gate.queue(resumed))
    gate.deliver(resumed) { Enroll.same(enrolled, Enroll.qr("fixture")) }
    gate.deliver(resumed) { error("duplicate") }
    assertTrue(gate.accepted)
    assertFalse(gate.queue(resumed))
    gate.close()
    assertNull(gate.open(true))
  }

  private val la = ZoneId.of("America/Los_Angeles")
  private fun ms(h: Int, m: Int) = ZonedDateTime.of(2026, 11, 26, h, m, 0, 0, la).toInstant().toEpochMilli()

  @Test fun ssrfAccepts() { assertNull(Ssrf.check("https://hooks.example.com/x?y=1")); assertNull(Ssrf.check("https://example.com:8443/a")) }

  @Test fun ssrfRejects() {
    val bad = mapOf("http://example.com" to "not_https", "https://localhost/x" to "local_name", "https://a.localhost/x" to "local_name", "https://printer.local/" to "local_name",
      "https://127.0.0.1/" to "ip_literal", "https://10.0.0.5/" to "ip_literal", "https://169.254.169.254/" to "ip_literal", "https://[::1]/" to "ip_literal",
      "https://2130706433/" to "single_label", "https://0x7f.0.0.1/" to "no_host", "https://user:pw@example.com/" to "userinfo", "https://intranet/" to "single_label",
      "ftp://example.com" to "not_https", "not a url" to "bad_url")
    bad.forEach { (u, why) -> assertEquals(u, why, Ssrf.check(u)) }
  }

  @Test fun ssrfAddresses() {
    listOf("127.0.0.1", "10.1.2.3", "192.168.1.1", "172.16.0.1", "169.254.1.1", "100.64.0.1", "0.0.0.0", "::1", "fe80::1", "fd00::1").forEach { assertTrue(it, Ssrf.badAddress(InetAddress.getByName(it))) }
    listOf("93.184.216.34", "8.8.8.8", "2606:4700:4700::1111").forEach { assertFalse(it, Ssrf.badAddress(InetAddress.getByName(it))) }
  }

  @Test fun enrollHashStableAndDistinct() {
    val a = Enroll.nfc("04AABB", "x"); assertEquals(a, Enroll.nfc("04aabb", "x")); assertEquals(64, a.length)
    assertNotEquals(a, Enroll.nfc("04aabb", "y")); assertNotEquals(Enroll.qr("hello"), Enroll.nfc("hello", "")); assertEquals(Enroll.qr(" hello "), Enroll.qr("hello"))
    assertTrue(Enroll.same(a, a)); assertFalse(Enroll.same(a, Enroll.qr("hello"))); assertFalse(Enroll.same(null, a)); assertFalse(Enroll.same(a, null))
  }

  @Test fun shakeThresholdAndGap() {
    val d = ShakeDetector(2.7f, 500)
    assertFalse(d.onSample(0, 0f, 0f, 9.8f))            // rest = 1 g
    assertFalse(d.onSample(10, 0f, 0f, 20f))            // ~2 g, below
    assertTrue(d.onSample(20, 0f, 0f, 30f))             // ~3.06 g
    assertFalse(d.onSample(300, 0f, 0f, 30f))           // inside the gap
    assertTrue(d.onSample(600, 20f, 20f, 20f))          // after the gap, ~3.5 g
    assertEquals(2, d.count)
  }

  @Test fun widgetText() {
    assertEquals("07:30", WidgetText.time(ms(7, 30), la, true)); assertEquals("19:30", WidgetText.time(ms(19, 30), la, true))
    assertEquals("7:30", WidgetText.time(ms(19, 30), la, false)); assertEquals("--:--", WidgetText.time(null, la, true))
    assertEquals(1, WidgetText.stage(null)); assertEquals(4, WidgetText.stage(ActiveInfo("o", "r", 9, 0))); assertEquals(2, WidgetText.stage(ActiveInfo("o", "r", 2, 0)))
    assertEquals("Next reminder 07:30", WidgetText.describe("07:30", 3, false)); assertEquals("Reminder stage 3", WidgetText.describe("07:30", 3, true))
  }

  private val ctx: Context = ContextWrapper(null)
  private class Stub(val act: ActiveInfo?, val nxt: NextInfo?, val boom: Boolean = false) : ExtrasHost {
    override fun next(ctx: Context) = if (boom) throw IllegalStateException() else nxt
    override fun active(ctx: Context) = act
    override fun challengeFor(ctx: Context, occId: String): Challenge? = null
    override fun checkIn(ctx: Context, occId: String, kind: String, proof: String) = false
    override fun openApp(ctx: Context, occId: String?) {}
    override fun createQuick(ctx: Context, minutesFromNow: Int): String? = null
  }

  @Test fun nullHostIsUnavailableNotCrash() {
    Extras.host = null
    assertNull(FaceModel.read(null, ctx, la, true)); assertNull(hostCall { it.active(ctx) })
  }

  @Test fun faceModelFromHost() {
    assertEquals(Face(1, "07:30", false), FaceModel.read(Stub(null, NextInfo("r", ms(7, 30))), ctx, la, true))
    assertEquals(Face(3, "07:30", true), FaceModel.read(Stub(ActiveInfo("o", "r", 3, ms(7, 30)), null), ctx, la, true))
    assertNull(FaceModel.read(Stub(null, null, boom = true), ctx, la, true))   // a throwing host degrades, never propagates
  }

  @Test fun hostCallSwallowsErrors() {
    Extras.host = Stub(null, null, boom = true)
    try { assertNull(hostCall { it.next(ctx) }) } finally { Extras.host = null }
  }
}

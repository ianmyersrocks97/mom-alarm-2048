package com.mominc.alarm2048.extra

import android.content.Context
import java.net.InetAddress
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Pure logic for the adapters (JVM-tested). Nothing here touches the alarm engine. */

/** Run a host call; a missing host or a throwing host is "unavailable" (null), never a crash in an output path. */
fun <T> hostCall(f: (ExtrasHost) -> T?): T? = Extras.host?.let { h -> try { f(h) } catch (_: Throwable) { null } }

object Enroll {
  /** Stable proof for a physical tag/code: sha256 of a domain-separated, normalised payload. Only the hash is ever stored. */
  fun hash(kind: String, vararg parts: String): String {
    val s = "mom2048|$kind|" + parts.joinToString("\u0000") { it.trim() }
    return MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
  }
  fun nfc(uidHex: String, ndef: String) = hash("nfc", uidHex.lowercase(), ndef)
  fun qr(text: String) = hash("qr", text)
  fun same(a: String?, b: String?) = a != null && b != null && MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}

object Ssrf {
  /** Returns null when the URL is acceptable, else a reason. https only, no userinfo, no localhost/IP literals/numeric hosts/.local names. */
  fun check(url: String): String? {
    val u = try { URI(url.trim()) } catch (_: Exception) { return "bad_url" }
    if (u.scheme?.lowercase() != "https") return "not_https"
    if (u.userInfo != null) return "userinfo"
    val h = (u.host ?: return "no_host").lowercase().trimEnd('.')
    if (h.contains(':') || h.startsWith("[")) return "ip_literal"
    if (h == "localhost" || h.endsWith(".localhost") || h.endsWith(".local") || h.endsWith(".internal") || h.endsWith(".lan") || h.endsWith(".home.arpa")) return "local_name"
    if (!h.contains('.')) return "single_label"
    val tld = h.substringAfterLast('.')  // a real TLD is never numeric or 0x..: that is an IPv4 literal in some notation
    if (tld.all { it.isDigit() } || tld.startsWith("0x") || h.startsWith("0x")) return "ip_literal"
    if (u.port != -1 && u.port !in 1..65535) return "bad_port"
    return null
  }
  /** After DNS: refuse any private/loopback/link-local/ULA/multicast answer (call right before connecting). */
  fun badAddress(a: InetAddress): Boolean {
    if (a.isAnyLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress || a.isSiteLocalAddress || a.isMulticastAddress) return true
    val b = a.address
    if (b.size == 16 && (b[0].toInt() and 0xfe) == 0xfc) return true                          // fc00::/7
    if (b.size == 4 && (b[0].toInt() and 0xff) == 100 && (b[1].toInt() and 0xc0) == 64) return true  // 100.64/10 CGNAT
    return false
  }
}

/** Shake counter: a sample whose magnitude exceeds [thresholdG] counts, at most once per [gapMs]. Thresholds are tunable per device. */
class ShakeDetector(private val thresholdG: Float = 2.7f, private val gapMs: Long = 500) {
  var count = 0; private set
  private var last = Long.MIN_VALUE
  fun onSample(tMs: Long, x: Float, y: Float, z: Float): Boolean {
    val g = Math.sqrt((x * x + y * y + z * z).toDouble()).toFloat() / 9.80665f
    if (g < thresholdG || (last != Long.MIN_VALUE && tMs - last < gapMs)) return false
    last = tMs; count++; return true
  }
}

object WidgetText {
  fun time(dueAt: Long?, zone: ZoneId, is24: Boolean): String =
    if (dueAt == null) "--:--" else DateTimeFormatter.ofPattern(if (is24) "HH:mm" else "h:mm", Locale.US).format(Instant.ofEpochMilli(dueAt).atZone(zone))
  fun stage(a: ActiveInfo?) = (a?.stage ?: 1).coerceIn(1, 4)
  fun describe(time: String, stage: Int, active: Boolean) = if (active) "Reminder stage $stage" else "Next reminder $time"
}

/** What the widget/tile/overlay show. Digits and face only; no title ever. */
data class Face(val stage: Int, val time: String, val active: Boolean)

object FaceModel {
  fun read(host: ExtrasHost?, ctx: Context, zone: ZoneId, is24: Boolean): Face? {
    host ?: return null
    return try {
      val a = host.active(ctx)
      val n = host.next(ctx)
      Face(WidgetText.stage(a), WidgetText.time(a?.dueAt ?: n?.dueAt, zone, is24), a != null)
    } catch (_: Throwable) { null }
  }
}

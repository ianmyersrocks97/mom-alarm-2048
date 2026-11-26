package com.mominc.alarm2048

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** Next due time of a contract reminder. [recur] is the updated recur object (skipNext consumed into `skip`, so recomputing later stays stable). */
data class Next(val at: Long, val recur: JSONObject)

/**
 * Recurrence per CONTRACT with java.time. A local time that does not exist (spring forward) is shifted forward by the gap and an ambiguous one
 * (fall back) fires once at the earlier instant: both are `ZonedDateTime.of` defaults.
 */
object Recurrence {
  private const val HORIZON_DAYS = 3700

  fun zoneOf(tz: JSONObject?, device: ZoneId = ZoneId.systemDefault()): ZoneId =
    if (tz?.optString("mode") == "fixed") try { ZoneId.of(tz.optString("zone")) } catch (_: Exception) { device } else device

  private fun strs(a: JSONArray?) = (0 until (a?.length() ?: 0)).map { a!!.optString(it) }

  private fun matches(r: JSONObject, d: LocalDate): Boolean = when (r.optString("kind", "daily")) {
    "daily" -> true
    "weekly" -> (0 until (r.optJSONArray("days")?.length() ?: 0)).any { r.optJSONArray("days")!!.optInt(it, -1) == d.dayOfWeek.value % 7 }
    "dates" -> d.toString() in strs(r.optJSONArray("dates"))
    "interval" -> {
      val start = try { LocalDate.parse(r.optString("start")) } catch (_: Exception) { null }
      val every = r.optInt("every", 1).coerceAtLeast(1)
      start != null && !d.isBefore(start) && java.time.temporal.ChronoUnit.DAYS.between(start, d) % every == 0L
    }
    "once" -> !r.isNull("date") && d.toString() == r.optString("date")
    else -> false
  }

  /** First occurrence strictly after [after] (epoch ms), or null when the rule has no more. */
  fun next(recur: JSONObject, time: String, zone: ZoneId, after: Long): Next? {
    val t = try { LocalTime.parse(time) } catch (_: Exception) { return null }
    val out = JSONObject(recur.toString())
    val skip = strs(out.optJSONArray("skip")).toMutableList()
    var skipNext = out.optBoolean("skipNext", false)
    val first = Instant.ofEpochMilli(after).atZone(zone).toLocalDate().minusDays(1)
    skip.removeAll { it < first.minusDays(1).toString() } // past exclusions are dead weight
    var found: Long? = null
    for (i in 0..HORIZON_DAYS) {
      val d = first.plusDays(i.toLong())
      if (!matches(recur, d) || d.toString() in skip) continue
      val at = ZonedDateTime.of(d, t, zone).toInstant().toEpochMilli()
      if (at <= after) continue
      if (skipNext) { skipNext = false; skip.add(d.toString()); continue }
      found = at; break
    }
    out.put("skip", JSONArray(skip.sorted())).put("skipNext", skipNext)
    return found?.let { Next(it, out) }
  }
}

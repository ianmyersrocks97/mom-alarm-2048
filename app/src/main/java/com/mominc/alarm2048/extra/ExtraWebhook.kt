package com.mominc.alarm2048.extra

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.Executors

/** Optional user-owned https endpoint. Off the main thread, 5 s timeouts, no redirects, failures recorded; ringing never waits on it. */
object ExtraWebhook {
  private val pool = Executors.newSingleThreadExecutor { r -> Thread(r, "extra-webhook").apply { isDaemon = true } }

  fun config(c: Context): Pair<String, String?>? = ExtrasStore.get(c, "webhook.url")?.let { it to ExtrasStore.get(c, "webhook.token") }
  fun set(c: Context, url: String?, token: String?): String? {
    if (url.isNullOrBlank()) { ExtrasStore.put(c, "webhook.url", null); ExtrasStore.put(c, "webhook.token", null); ExtrasStore.put(c, "webhook.last", null); return null }
    Ssrf.check(url)?.let { return it }
    ExtrasStore.put(c, "webhook.url", url.trim()); ExtrasStore.put(c, "webhook.token", token?.takeIf { it.isNotBlank() }); ExtrasStore.put(c, "webhook.last", null)
    return null
  }
  /** "ok:<http code>" | "fail:<reason>" | null when never sent. */
  fun last(c: Context) = ExtrasStore.get(c, "webhook.last")

  fun fire(c: Context, occId: String, stage: Int, dueAt: Long) {
    val (url, token) = config(c) ?: return
    val app = c.applicationContext
    try { pool.execute { ExtrasStore.put(app, "webhook.last", post(url, token, occId, stage, dueAt)) } } catch (_: Throwable) {}
  }

  /** Synchronous; returns the status string that is recorded. Never throws. */
  fun post(url: String, token: String?, occId: String, stage: Int, dueAt: Long): String {
    try {
      Ssrf.check(url)?.let { return "fail:$it" }
      val u = URL(url)
      if (InetAddress.getAllByName(u.host).any { Ssrf.badAddress(it) }) return "fail:private_address" // ponytail: resolve-then-connect, small DNS-rebind window; pin the IP if the threat model needs it
      val body = JSONObject().put("occId", occId).put("stage", stage).put("dueAt", dueAt).toString().toByteArray()
      val k = u.openConnection() as HttpURLConnection
      k.instanceFollowRedirects = false; k.connectTimeout = 5000; k.readTimeout = 5000; k.requestMethod = "POST"; k.doOutput = true
      k.setRequestProperty("Content-Type", "application/json")
      if (token != null) k.setRequestProperty("Authorization", "Bearer $token")
      k.outputStream.use { it.write(body) }
      val code = k.responseCode; k.disconnect()
      return if (code in 200..299) "ok:$code" else "fail:http_$code"
    } catch (e: Throwable) { return "fail:" + (e.javaClass.simpleName.ifEmpty { "error" }) }
  }
}

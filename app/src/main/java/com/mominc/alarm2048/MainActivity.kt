package com.mominc.alarm2048

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

private const val ORIGIN = "https://appassets.androidplatform.net"

/** Hosts the bundled mini-computer + 2048 board. Leaving the Activity never completes an alarm occurrence. */
class MainActivity : Activity() {
  private lateinit var web: WebView

  @SuppressLint("SetJavaScriptEnabled")
  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    val loader = WebViewAssetLoader.Builder().setDomain("appassets.androidplatform.net")
      .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this)).build()
    if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) WebView.setWebContentsDebuggingEnabled(true) // debug builds only
    web = WebView(this).apply {
      settings.javaScriptEnabled = true
      settings.allowFileAccess = false
      settings.allowContentAccess = false
      settings.blockNetworkLoads = true
      setBackgroundColor(0xFF1C0A3D.toInt())
      webChromeClient = object : android.webkit.WebChromeClient() {
        override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean { android.util.Log.i("MomAlarmJS", "${m.message()} (${m.sourceId()}:${m.lineNumber()})"); return true }
      }
      webViewClient = object : WebViewClient() {
        override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? = loader.shouldInterceptRequest(r.url)
        override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest) = !r.url.toString().startsWith("$ORIGIN/assets/") // never navigate away
      }
    }
    // Origin-restricted listener: only our own bundled origin can reach the native bridge, main frame only.
    check(WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) { "WebView too old" }
    WebViewCompat.addWebMessageListener(web, "MomAlarmNative", setOf(ORIGIN)) { _, msg: WebMessageCompat, origin: Uri, isMain: Boolean, reply: JavaScriptReplyProxy ->
      if (isMain && origin.toString() == ORIGIN) msg.data?.let { reply.postMessage(Bridge.handle(this, it, ::requestPermissions)) }
    }
    setContentView(web)
    web.loadUrl("$ORIGIN/assets/web/index.html")
    if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, OnBackInvokedCallback { back() })
  }

  @Deprecated("pre-33 back")
  override fun onBackPressed() = back()

  private fun back() = web.evaluateJavascript("window.momBack?momBack():false") { if (it != "true") finish() }

  override fun onNewIntent(i: Intent) { super.onNewIntent(i); setIntent(i); refresh() }
  override fun onResume() { super.onResume(); Engine.arm(this); refresh() } // returning from a permission screen re-arms
  private fun refresh() { if (::web.isInitialized) web.evaluateJavascript("window.momRefresh&&momRefresh()", null) }
  override fun onDestroy() { web.destroy(); super.onDestroy() }

  /** Notification permission (runtime, 33+) then exact-alarm special access (31-32; auto-granted via USE_EXACT_ALARM on 33+). */
  private fun requestPermissions() {
    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
      requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    } else if (!Engine.canNotify(this)) {
      startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    } else if (!Engine.canExact(this)) {
      startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
    }
  }

  override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
    super.onRequestPermissionsResult(code, p, r)
    Engine.arm(this)
    if (!Engine.canExact(this)) requestPermissions() // chain into exact-alarm access
    refresh()
  }
}

/** Small versioned bridge: context / persist / solved / lost / setAlarm / permissions. Everything is validated against native state. */
object Bridge {
  fun handle(c: android.content.Context, raw: String, askPermissions: () -> Unit): String {
    val id = try { JSONObject(raw).opt("id") } catch (e: Exception) { null }
    return try {
      val m = JSONObject(raw)
      if (m.optInt("v") != 1) return err(id, "version")
      val occ = if (m.isNull("occId")) null else m.optString("occId")
      val board = if (m.isNull("boardId")) null else m.optString("boardId")
      val token = m.optString("token", null)
      when (m.optString("type")) {
        "context" -> ok(id, context(c))
        "persist" -> if (!Engine.tokens.valid(token, occ, board)) err(id, "stale") else {
          Engine.mutate(c, { s -> Core.persist(s, occ, board, m.getString("snapshot"), m.optLong("score"), m.optInt("moves")) to Unit })
          ok(id, null)
        }
        "solved" -> if (occ == null || board == null || !Engine.tokens.valid(token, occ, board)) err(id, "stale")
        else if (m.optInt("value") != Cfg.WIN_VALUE || m.optInt("tier") < Cfg.WIN_TIER) err(id, "not2048")
        else Engine.solved(c, occ, board, m.getInt("tier")).let { if (it == Solve.REJECTED) err(id, "rejected") else ok(id, null) }
        "lost" -> if (occ == null || board == null || !Engine.tokens.valid(token, occ, board)) err(id, "stale")
        else { Engine.lost(c, occ, board); ok(id, context(c)) }
        "setAlarm" -> { Engine.setAlarm(c, m.getInt("hour"), m.getInt("minute")); ok(id, context(c)) }
        "permissions" -> { askPermissions(); ok(id, null) }
        else -> err(id, "unknown")
      }
    } catch (e: Exception) { err(id, "bad:" + e.javaClass.simpleName) }
  }

  private fun ok(id: Any?, ctx: JSONObject?) = JSONObject().put("id", id).put("ok", true).put("ctx", ctx ?: JSONObject.NULL).toString()
  private fun err(id: Any?, why: String) = JSONObject().put("id", id).put("ok", false).put("err", why).toString()

  private fun context(c: android.content.Context): JSONObject {
    val s = Engine.load(c)
    val j = JSONObject().put("tier", Cfg.WIN_TIER).put("value", Cfg.WIN_VALUE).put("schema", Cfg.BOARD_SCHEMA)
      .put("notify", Engine.canNotify(c)).put("exact", Engine.canExact(c))
    s.sched?.let { j.put("sched", JSONObject().put("hour", it.hour).put("minute", it.minute).put("armed", it.armed).put("nextDue", it.nextDue)) }
    if (s.active && s.board != null) {
      j.put("alarm", JSONObject().put("occId", s.occ!!.id).put("boardId", s.board.id).put("token", Engine.tokens.issue(s.occ.id, s.board.id))
        .put("snapshot", s.board.snapshot ?: JSONObject.NULL).put("score", s.board.score).put("moves", s.board.moves))
    }
    j.put("free", JSONObject().put("token", Engine.tokens.issue(null, null)).put("snapshot", s.free.snapshot ?: JSONObject.NULL).put("score", s.free.score).put("moves", s.free.moves))
    return j
  }
}

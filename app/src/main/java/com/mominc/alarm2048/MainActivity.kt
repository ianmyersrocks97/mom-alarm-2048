package com.mominc.alarm2048

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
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
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId

private const val ORIGIN = "https://appassets.androidplatform.net"

/** What the bridge needs from the Activity: system screens and the native "Arm this alarm" confirmation. */
interface Host {
  fun askPermissions()
  fun askFullScreen()
  fun confirm(title: String, message: String, yes: String, no: String, answer: (Boolean) -> Unit)
}

/** Hosts the bundled mini-computer + 2048 board. Leaving the Activity never completes an alarm occurrence. */
class AlarmActivity : Activity(), Host {
  private lateinit var web: WebView
  private lateinit var banner: android.widget.TextView
  /** Never offers, downloads or installs while an occurrence is active (its game / alarm UI / ring belong to it) or the sound is playing. */
  private val updater: ReleaseUpdater by lazy {
    ReleaseUpdater(this, isBusy = { Engine.load(this).let { it.active || it.ses.soundOn } },
      onOffer = { e -> showBanner("Update available (v${e.versionName}). Tap to install.") { updater.install() } },
      onMessage = { showBanner(it, null) })
  }

  /** Small non-blocking card over the web UI; a tap runs [tap] (the install), otherwise it only informs. */
  private fun showBanner(text: String, tap: (() -> Unit)?) {
    banner.text = text; banner.visibility = android.view.View.VISIBLE
    banner.setOnClickListener(tap?.let { t -> android.view.View.OnClickListener { banner.setOnClickListener(null); t() } })
  }

  @SuppressLint("SetJavaScriptEnabled")
  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    if (intent.getBooleanExtra(Engine.EXTRA_FULL, false)) { setShowWhenLocked(true); setTurnScreenOn(true) } // only for the opted-in full-screen alarm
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
      if (isMain && origin.toString() == ORIGIN) msg.data?.let { Bridge.handle(this, it, this) { out -> reply.postMessage(out) } }
    }
    banner = android.widget.TextView(this).apply {
      setBackgroundColor(0xFFFFD36E.toInt()); setTextColor(0xFF2A0A44.toInt()); textSize = 14f; setPadding(24, 20, 24, 20); visibility = android.view.View.GONE
    }
    setContentView(android.widget.FrameLayout(this).apply {
      addView(web, android.widget.FrameLayout.LayoutParams(-1, -1))
      addView(banner, android.widget.FrameLayout.LayoutParams(-1, -2, android.view.Gravity.TOP))
    })
    web.loadUrl("$ORIGIN/assets/web/index.html")
    if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, OnBackInvokedCallback { back() })
    openedFromNotice(intent)
  }

  @Deprecated("pre-33 back")
  override fun onBackPressed() = back()

  private fun back() = web.evaluateJavascript("window.momBack?momBack():false") { if (it != "true") finish() }

  /** Tapping an alert means the person is looking at the app: the current sound stops, the escalation carries on, nothing is dismissed. */
  private fun openedFromNotice(i: Intent) { // a full-screen launch is the system showing the alarm, not a touch: no ack, the web acks on the first tap
    if (i.getBooleanExtra(Engine.EXTRA_SETTINGS, false)) Engine.wantSettings = true // the stage 4 "Reminder settings" action
    if (!i.getBooleanExtra(Engine.EXTRA_FULL, false)) i.getStringExtra(Engine.EXTRA_OCC)?.let { Engine.ack(this, it) }
  }

  override fun onNewIntent(i: Intent) { super.onNewIntent(i); setIntent(i); openedFromNotice(i); refresh() }
  override fun onResume() { super.onResume(); Engine.arm(this); refresh(); updater.onResume() } // returning from a permission screen re-arms
  override fun onPause() { Sounds.stopPreview(); updater.onPause(); super.onPause() }
  private fun refresh() { if (::web.isInitialized) web.evaluateJavascript("window.momRefresh&&momRefresh()", null) }
  override fun onDestroy() { Sounds.stopPreview(); web.destroy(); super.onDestroy() }

  /** Notification permission (runtime, 33+) then exact-alarm special access (31-32; auto-granted via USE_EXACT_ALARM on 33+). */
  override fun askPermissions() {
    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
      requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    } else if (!Engine.canNotify(this)) {
      startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    } else if (!Engine.canExact(this)) {
      startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
    }
  }

  /** Android 14+: full-screen alarms are a special access the person grants in Settings. */
  override fun askFullScreen() {
    if (Build.VERSION.SDK_INT >= 34) startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT, Uri.parse("package:$packageName")))
  }

  override fun confirm(title: String, message: String, yes: String, no: String, answer: (Boolean) -> Unit) {
    var done = false
    fun once(v: Boolean) { if (!done) { done = true; answer(v) } }
    AlertDialog.Builder(this).setTitle(title).setMessage(message).setCancelable(false)
      .setPositiveButton(yes) { _, _ -> once(true) }.setNegativeButton(no) { _, _ -> once(false) }.show()
  }

  override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
    super.onRequestPermissionsResult(code, p, r)
    Engine.arm(this)
    if (!Engine.canExact(this)) askPermissions() // chain into exact-alarm access
    refresh()
  }
}

/** Small versioned bridge. Everything is validated against native state; nothing here can complete an occurrence except a validated solve / task-done. */
object Bridge {
  fun handle(c: android.content.Context, raw: String, host: Host, reply: (String) -> Unit) {
    val id = try { JSONObject(raw).opt("id") } catch (e: Exception) { null }
    try {
      val m = JSONObject(raw)
      if (m.optInt("v") != 1) return reply(err(id, "version"))
      val occ = if (m.isNull("occId")) null else m.optString("occId")
      val board = if (m.isNull("boardId")) null else m.optString("boardId")
      val token = m.optString("token", null)
      val alarmOk = occ != null && Engine.tokens.valid(token, occ, board)
      reply(when (m.optString("type")) {
        "context" -> ok(id, context(c))
        "persist" -> if (!Engine.tokens.valid(token, occ, board)) err(id, "stale") else {
          Engine.persist(c, occ, board, m.getString("snapshot"), m.optLong("score"), m.optInt("moves"))
          ok(id, null)
        }
        "ack" -> if (!alarmOk) err(id, "stale") else { Engine.ack(c, occ!!); ok(id, null) } // no context: re-issuing tokens here would stale the live session
        "solved" -> if (!alarmOk || board == null) err(id, "stale")
        else if (m.optInt("value") != Cfg.WIN_VALUE || m.optInt("tier") < Cfg.WIN_TIER) err(id, "not2048")
        else Engine.solved(c, occ!!, board, m.getInt("tier")).let { if (it == Solve.REJECTED) err(id, "rejected") else ok(id, context(c)) }
        "emergency" -> if (!alarmOk) err(id, "stale") else if (m.optLong("heldMs") < Cfg.EMERGENCY_HOLD_MS) err(id, "hold") else { Engine.emergency(c, occ!!); ok(id, context(c)) }
        "lost" -> if (!alarmOk || board == null) err(id, "stale") else if (Engine.lost(c, occ!!, board)) ok(id, context(c)) else err(id, "playable")
        "turnOff" -> when (val r = Engine.turnOff(c)) {
          is Off.Ok -> ok(id, context(c))
          is Off.Locked -> locked(id, r.remainingMs)
          Off.NoReminder -> err(id, "none")
        }
        "stage" -> ok(id, JSONObject().put("stage", Engine.stage(Engine.load(c)) + 1).put("unlockAt", Core.offUnlockAt(Engine.load(c))))
        "arm" -> { arm(c, m, host, id, reply); return }
        "preview" -> if (Sounds.startPreview(c, m.optString("sound"))) ok(id, null) else err(id, "preview")
        "previewStop" -> { Sounds.stopPreview(); ok(id, null) }
        "permissions" -> { host.askPermissions(); ok(id, null) }
        "fullScreen" -> { host.askFullScreen(); ok(id, null) }
        else -> err(id, "unknown")
      })
    } catch (e: Exception) { reply(err(id, "bad:" + e.javaClass.simpleName)) }
  }

  /** Setup -> native "Arm this alarm" confirmation (full summary) -> schedule revision saved WITH the confirmation. Cancel changes nothing. */
  private fun arm(c: android.content.Context, m: JSONObject, host: Host, id: Any?, reply: (String) -> Unit) {
    val j = m.getJSONObject("cfg")
    val task = if (j.isNull("task")) null else j.optString("task").trim().ifEmpty { null }
    val cfg = Config(if (j.isNull("sound")) null else j.optString("sound"), 3, j.optBoolean("followUps"), j.optBoolean("vibrate"),
      false, j.optBoolean("fullScreen"), task?.take(Cfg.LABEL_MAX))
    val d = Draft(m.getInt("hour"), m.getInt("minute"), cfg)
    when (val r = Core.apply(Engine.load(c), d, null, System.currentTimeMillis(), ZoneId.systemDefault())) {
      is Applied.Ok -> reply(ok(id, context(c))) // unchanged and already confirmed
      Applied.BadSound -> reply(err(id, "sound"))
      is Applied.Locked -> reply(locked(id, r.remainingMs))
      Applied.NeedsConfirm -> {
        val summary = Core.summary(d) + "\n\n" + Cfg.LONG_NAME
        host.confirm("Arm this alarm", summary, "Arm this alarm", "Back") { yes ->
          if (!yes) return@confirm reply(err(id, "cancelled"))
          val r = Engine.apply(c, d, System.currentTimeMillis())
          reply(if (r is Applied.Ok) ok(id, context(c)) else if (r is Applied.Locked) locked(id, r.remainingMs) else err(id, "rejected"))
        }
      }
    }
  }

  private fun ok(id: Any?, ctx: JSONObject?) = JSONObject().put("id", id).put("ok", true).put("ctx", ctx ?: JSONObject.NULL).toString()
  private fun locked(id: Any?, ms: Long) = JSONObject().put("id", id).put("ok", false).put("err", "locked").put("remainingMs", ms).toString()
  private fun err(id: Any?, why: String) = JSONObject().put("id", id).put("ok", false).put("err", why).toString()

  private fun cfgJson(g: Config) = JSONObject().put("sound", g.sound ?: JSONObject.NULL).put("intensity", g.intensity).put("followUps", g.followUps)
    .put("vibrate", g.vibrate).put("fullScreen", g.fullScreen).put("task", g.task ?: JSONObject.NULL)

  private fun context(c: android.content.Context): JSONObject {
    val s = Engine.load(c)
    val j = JSONObject().put("tier", Cfg.WIN_TIER).put("value", Cfg.WIN_VALUE).put("schema", Cfg.BOARD_SCHEMA)
      .put("notify", Engine.canNotify(c)).put("exact", Engine.canExact(c)).put("fullScreenOk", Engine.canFullScreen(c))
      .put("sounds", JSONArray(Cfg.SOUNDS.map { JSONObject().put("id", it.key).put("name", it.value) }))
    s.sched?.let {
      j.put("sched", JSONObject().put("hour", it.hour).put("minute", it.minute).put("armed", it.armed).put("enabled", it.enabled).put("nextDue", it.nextDue)
        .put("cfg", cfgJson(it.cfg)).put("confirmedAt", it.conf?.takeIf { cf -> cf.cfgRev == it.cfgRev }?.at ?: JSONObject.NULL).put("legacy", it.cfg.sound == null))
    }
    val o = s.occ
    if (s.active && o != null && s.board != null) {
      j.put("alarm", JSONObject().put("occId", o.id).put("boardId", s.board.id).put("token", Engine.tokens.issue(o.id, s.board.id))
        .put("snapshot", s.board.snapshot ?: JSONObject.NULL).put("score", s.board.score).put("moves", s.board.moves)
        .put("task", o.cfg.task ?: JSONObject.NULL))
    }
    j.put("stage", Engine.stage(s) + 1).put("unlockAt", Core.offUnlockAt(s)).put("settings", Engine.wantSettings.also { Engine.wantSettings = false })
    j.put("last", o?.let { JSONObject().put("state", it.state.name).put("reason", it.reason) } ?: JSONObject.NULL)
    j.put("free", JSONObject().put("token", Engine.tokens.issue(null, null)).put("snapshot", s.free.snapshot ?: JSONObject.NULL).put("score", s.free.score).put("moves", s.free.moves))
    return j
  }
}

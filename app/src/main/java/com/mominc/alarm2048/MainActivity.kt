package com.mominc.alarm2048

import android.Manifest
import android.animation.ObjectAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject

private const val ORIGIN = "https://appassets.androidplatform.net"
private const val REQ_NOTIFY = 1
private const val REQ_EXPORT = 20
private const val REQ_IMPORT = 21
private const val REQ_PERM = 22
private const val REQ_CHOOSE = 23
private val BORDER = intArrayOf(0xFFFFD36E.toInt(), 0xFFFF9A3C.toInt(), 0xFFFF4D4D.toInt(), 0xFFB00020.toInt())

/**
 * Hosts the bundled web UI + 2048 board and, for an alarm, the native presentation: over the lock screen / screen on (only when the occurrence's
 * record asks and the system launched it as a full-screen alarm), keep-screen-on, window brightness, a colored border with an optional slow pulse.
 * Everything applied is restored in [onPause]. Leaving the Activity never completes an alarm occurrence.
 */
class AlarmActivity : Activity(), Host {
  private lateinit var web: WebView
  private lateinit var banner: android.widget.TextView
  private lateinit var border: View
  private lateinit var content: android.widget.LinearLayout
  private val strokeWidth get() = (resources.displayMetrics.density * 10).toInt()
  private fun setBorder(enabled: Boolean) {
    val gap = if (enabled) strokeWidth else 0
    content.setPadding(gap, gap, gap, gap)
    border.visibility = if (enabled) View.VISIBLE else View.GONE
    if (!enabled) { pulse?.cancel(); pulse = null }
  }
  private var pulse: ObjectAnimator? = null
  private var pendingExport: Pair<String, (Boolean) -> Unit>? = null
  private var pendingImport: ((String?) -> Unit)? = null
  private var chooser: android.webkit.ValueCallback<Array<Uri>>? = null

  /** Never offers, downloads or installs while an occurrence is active (its game / alarm UI / ring belong to it), the sound is playing,
   *  or a reminder is due within 10 minutes (an install restarts the process; MY_PACKAGE_REPLACED re-arms, but never race a due alarm). */
  private val updater: ReleaseUpdater by lazy {
    ReleaseUpdater(this, isBusy = {
      val now = System.currentTimeMillis()
      Engine.load(this).entries.any { it.st.active || it.st.sched?.let { s -> s.enabled && s.nextDue - now in 0..10 * 60_000L } == true } || RingService.owner != null
    },
      onOffer = { e -> Updates.phase = "available"; Updates.version = e.versionName; showBanner("Update available (v${e.versionName}). Tap to install.") { updater.install() } },
      onMessage = {
        Updates.phase = when { it.startsWith("Downloading") -> "downloading"; it.startsWith("Update failed") -> "error"; it.contains("ready") -> "ready"; else -> Updates.phase }
        // download progress + failures = the centre battery (every app update shows as one); prompts stay on the small banner
        when {
          it.startsWith("Downloading") -> { banner.visibility = View.GONE; battery.show(0) }
          it.startsWith("Update failed") || it.startsWith("Install") -> { banner.visibility = View.GONE; battery.fail(it) }
          else -> { battery.hide(); showBanner(it, null) }
        }
      },
      onProgress = { battery.show(it) })
  }
  private lateinit var battery: UpdateBattery

  /** Small non-blocking card above the web UI; a tap runs [tap] (the install), otherwise it only informs. */
  private fun showBanner(text: String, tap: (() -> Unit)?) {
    banner.text = text; banner.visibility = View.VISIBLE
    banner.setOnClickListener(tap?.let { t -> View.OnClickListener { banner.setOnClickListener(null); t() } })
  }

  @SuppressLint("SetJavaScriptEnabled")
  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    WindowCompat.setDecorFitsSystemWindows(window, false)
    window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    val loader = WebViewAssetLoader.Builder().setDomain("appassets.androidplatform.net")
      // the shared UI asks for the site's stage art (ui/settings.js: ../stages/stageN.webp); the APK carries the same four faces as bundled PNGs. Registered first: the first matching prefix wins.
      .addPathHandler("/assets/web/stages/", WebViewAssetLoader.PathHandler { p ->
        val n = Regex("stage([1-4])[.]webp").matchEntire(p)?.groupValues?.get(1) ?: return@PathHandler null
        try { WebResourceResponse("image/png", null, assets.open("web/stage/stage$n.png")) } catch (_: Exception) { null }
      })
      .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this)).build()
    if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0) WebView.setWebContentsDebuggingEnabled(true) // debug builds only
    web = WebView(this).apply {
      settings.javaScriptEnabled = true
      settings.domStorageEnabled = true   // web-only prefs (default alarm game, per-attempt game rounds, 2048 colours); every read falls back safely when storage is unavailable (Direct Boot)
      settings.allowFileAccess = false
      settings.allowContentAccess = false
      settings.blockNetworkLoads = true
      setBackgroundColor(0xFF1C0A3D.toInt())
      webChromeClient = object : android.webkit.WebChromeClient() {
        override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean { android.util.Log.i("MomAlarmJS", "${m.message()} (${m.sourceId()}:${m.lineNumber()})"); return true }
        /** The settings UI's Import uses <input type=file>: route it through the system file picker (SAF). */
        override fun onShowFileChooser(v: WebView, cb: android.webkit.ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
          chooser?.onReceiveValue(null); chooser = cb
          return try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_CHOOSE); true } catch (_: Exception) { chooser = null; cb.onReceiveValue(null); false }
        }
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
      setBackgroundColor(0xFFFFD36E.toInt()); setTextColor(0xFF2A0A44.toInt()); textSize = 14f; setPadding(24, 20, 24, 20); visibility = View.GONE
    }
    border = View(this).apply { visibility = View.GONE; isClickable = false; isFocusable = false }
    // Inset the frame once. Android reports overlapping IME/system/cutout insets as
    // the maximum on each edge. The visible ring and update UI consume real space.
    content = android.widget.LinearLayout(this).apply {
      orientation = android.widget.LinearLayout.VERTICAL
      addView(banner, android.widget.LinearLayout.LayoutParams(-1, -2))
      battery = UpdateBattery(this@AlarmActivity)
      addView(battery, android.widget.LinearLayout.LayoutParams(-2, -2).apply {
        gravity = android.view.Gravity.CENTER_HORIZONTAL
      })
      addView(web, android.widget.LinearLayout.LayoutParams(-1, 0, 1f))
    }
    setContentView(android.widget.FrameLayout(this).apply {
      addView(content, android.widget.FrameLayout.LayoutParams(-1, -1))
      addView(border, android.widget.FrameLayout.LayoutParams(-1, -1))
      ViewCompat.setOnApplyWindowInsetsListener(this) { view, insets ->
        val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
            WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
        view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
        WindowInsetsCompat.CONSUMED
      }
      post { ViewCompat.requestApplyInsets(this) }
    })
    web.loadUrl("$ORIGIN/assets/web/index.html")
    if (Build.VERSION.SDK_INT >= 33) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, OnBackInvokedCallback { back() })
    openedFromNotice(intent)
    applyPresentation() // before the first frame, so a full-screen alarm shows over the keyguard
  }

  @Deprecated("pre-33 back")
  override fun onBackPressed() = back()

  private fun back() = web.evaluateJavascript("window.momBack?momBack():false") { if (it != "true") finish() }

  /** Tapping an alert means the person is looking at the app: the current sound stops, the escalation carries on, nothing is dismissed. */
  private fun openedFromNotice(i: Intent) { // a full-screen launch is the system showing the alarm, not a touch: no ack, the web acks on the first tap
    if (i.getBooleanExtra(Engine.EXTRA_SETTINGS, false)) Engine.wantSettings = true // the stage 4 "Reminder settings" action
    if (!i.getBooleanExtra(Engine.EXTRA_FULL, false)) i.getStringExtra(Engine.EXTRA_OCC)?.let { Engine.ack(this, it) }
  }

  // ---- alarm presentation (native, restored on exit) -------------------------------------------------------------
  /** The occurrence the screen is about: the one in the intent while active, else the highest-stage one. */
  private fun target(): Entry? {
    val s = Engine.load(this)
    return s.byOcc(intent.getStringExtra(Engine.EXTRA_OCC))?.takeIf { it.st.active } ?: s.byOcc(Core.leader(s.occs(), Engine.now())?.id)
  }

  private fun applyPresentation() {
    val e = target()?.takeIf { it.st.active }
    if (e == null) return clearPresentation()
    val d = e.occDef ?: e.live ?: e.def
    val pr = d.getJSONObject("present"); val sc = d.getJSONObject("screen")
    val full = intent.getBooleanExtra(Engine.EXTRA_FULL, false)
    if (pr.optBoolean("lockScreen")) setShowWhenLocked(true) // an alarm the person asked to see on the lock screen shows there however it was opened; it never bypasses the credential
    if (full && pr.optBoolean("wake")) { setTurnScreenOn(true) }
    if (pr.optBoolean("wake")) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    window.attributes = window.attributes.apply { screenBrightness = sc.optInt("brightness", 100).coerceIn(1, 100) / 100f }
    val stage = (Core.stageAt(e.st.occ!!, Engine.now())).coerceIn(0, 3).takeIf { Core.escalates(e.st.occ.cfg) } ?: 0
    if (sc.optBoolean("border", true)) {
      border.background = GradientDrawable().apply { setStroke(strokeWidth, BORDER[stage]); setColor(0) }
      setBorder(true)
      pulse?.cancel()
      val calm = Engine.load(this).prefs.optBoolean("reducedMotion")
      if (sc.optBoolean("pulse") && !calm) pulse = ObjectAnimator.ofFloat(border, View.ALPHA, 0.35f, 1f).apply { duration = 1600; repeatCount = ObjectAnimator.INFINITE; repeatMode = ObjectAnimator.REVERSE; start() }
      else border.alpha = 1f
    } else setBorder(false)
    if (full) Engine.recordDiag(this, "lockScreen", getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked, if (getSystemService(android.app.KeyguardManager::class.java).isKeyguardLocked) "shown_over_keyguard" else "shown_unlocked")
  }

  private fun clearPresentation() {
    setBorder(false)
    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    window.attributes = window.attributes.apply { screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE }
    setShowWhenLocked(false); setTurnScreenOn(false)
  }

  override fun emit(evt: String) { runOnUiThread { if (::web.isInitialized) web.evaluateJavascript("window.momEvent&&momEvent('$evt')", null) } }

  override fun onNewIntent(i: Intent) { super.onNewIntent(i); setIntent(i); openedFromNotice(i); refresh() }
  override fun onStart() { super.onStart(); StageIcons.visible = true }
  override fun onStop() { StageIcons.visible = false; StageIcons.flush(this); super.onStop() }
  override fun onResume() { super.onResume(); Engine.arm(this); applyPresentation(); refresh(); updater.onResume() } // returning from a permission screen re-arms
  override fun onPause() { Audition.stop(); clearPresentation(); updater.onPause(); super.onPause() }
  private fun refresh() { if (::web.isInitialized) { web.evaluateJavascript("window.momRefresh&&momRefresh()", null); emit("snapshot"); emit("capability"); emit("change") } }
  override fun onDestroy() { Audition.stop(); clearPresentation(); web.destroy(); super.onDestroy() }

  /** That capability's own grant only: its runtime permission dialog, else its own settings page; nothing for a capability that has neither. */
  override fun request(cap: String) {
    val perm = when (cap) {
      "notify" -> if (Build.VERSION.SDK_INT >= 33) Manifest.permission.POST_NOTIFICATIONS else null
      "qr" -> Manifest.permission.CAMERA
      "motion" -> if (Build.VERSION.SDK_INT >= 29) Manifest.permission.ACTIVITY_RECOGNITION else null
      else -> null
    }
    if (perm != null && Caps.all(this).getJSONObject(cap).getString("state") == "permission" && declared(perm) && checkSelfPermission(perm) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
      requestPermissions(arrayOf(perm), REQ_PERM); return
    }
    Caps.intentFor(this, cap)?.let { try { startActivity(it) } catch (e: Exception) { android.util.Log.w("MomAlarm", "no screen for $cap: $e") } }
  }

  private fun declared(perm: String) = try {
    @Suppress("DEPRECATION") packageManager.getPackageInfo(packageName, android.content.pm.PackageManager.GET_PERMISSIONS).requestedPermissions?.contains(perm) == true
  } catch (_: Exception) { false }

  override fun exportFile(text: String, done: (Boolean) -> Unit) {
    pendingExport = text to done
    startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("application/json").putExtra(Intent.EXTRA_TITLE, "moms-2048-reminders.json"), REQ_EXPORT)
  }

  override fun importFile(done: (String?) -> Unit) {
    pendingImport = done
    startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_IMPORT)
  }

  @Deprecated("SAF result")
  override fun onActivityResult(req: Int, res: Int, data: Intent?) {
    super.onActivityResult(req, res, data)
    val uri = data?.data
    if (req == REQ_EXPORT) {
      val p = pendingExport; pendingExport = null
      val ok = res == RESULT_OK && uri != null && try { contentResolver.openOutputStream(uri)?.use { it.write(p!!.first.toByteArray()) } != null } catch (_: Exception) { false }
      p?.second?.invoke(ok)
    } else if (req == REQ_CHOOSE) {
      chooser?.onReceiveValue(if (res == RESULT_OK && uri != null) arrayOf(uri) else null); chooser = null
    } else if (req == REQ_IMPORT) {
      val cb = pendingImport; pendingImport = null
      val text = if (res == RESULT_OK && uri != null) try { contentResolver.openInputStream(uri)?.use { it.readNBytes(Bridge.MAX_TEXT + 1).toString(Charsets.UTF_8) } } catch (_: Exception) { null } else null
      cb?.invoke(text)
    }
  }

  override fun checkUpdate() { runOnUiThread { updater.check() } }
  override fun applyUpdate() { runOnUiThread { updater.install() } }

  override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) {
    super.onRequestPermissionsResult(code, p, r)
    Engine.arm(this)
    refresh()
  }
}

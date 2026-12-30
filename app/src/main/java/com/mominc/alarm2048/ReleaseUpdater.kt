package com.mominc.alarm2048

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import org.json.JSONObject

/**
 * MOM's suite native self-update (CONTRACT "Native update check"). One self-contained, package-agnostic file:
 * a copy only needs its `package` line changed. No third-party libraries, no logging (callers may carry stream keys).
 *
 * Flow: check (launch / resume / network / <=6 h timer) -> signature verified over the RAW manifest bytes BEFORE parsing
 * -> offer "Update available" via [onOffer] (non-blocking, host draws it) -> download only after [install] is called by a
 * user tap -> sha256 + size + archive package/versionCode/signer checks -> PackageInstaller session (system confirm dialog).
 * Nothing is offered, downloaded or installed while [isBusy] is true.
 */
object ReleaseLogic {
  const val MANIFEST_URL = "https://mominc.online/apps/releases.json"
  const val SIG_URL = "https://mominc.online/apps/releases.json.sig"
  const val PUBLIC_KEY_B64 = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEcBUWrysCdm9LWngf7q++NDkA0aBfDbwlmxtIji5el+RTKaLsh0eyf0p9lq2mJJRRYbQQnerFWc5O03dbRb+OPg=="
  const val MIN_BACKOFF_MS = 60_000L
  const val MAX_BACKOFF_MS = 6 * 3_600_000L

  data class Entry(val versionCode: Long, val versionName: String, val url: String, val sha256: String, val signerSha256: String, val size: Long, val notes: String)

  /** ECDSA P-256 / SHA-256, DER signature (base64) over the exact manifest bytes. Any error = false. */
  fun verify(manifest: ByteArray, sigB64: String, pubB64: String = PUBLIC_KEY_B64): Boolean = try {
    val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(pubB64)))
    Signature.getInstance("SHA256withECDSA").run {
      initVerify(pub); update(manifest)
      verify(Base64.getMimeDecoder().decode(sigB64.trim()))
    }
  } catch (_: Exception) { false }

  private val HEX64 = Regex("[0-9a-fA-F]{64}")

  /** Highest android entry for [pkg] with versionCode > installed and minSdk <= sdk; malformed entries are skipped. Call only after [verify]. */
  fun select(manifest: ByteArray, pkg: String, installed: Long, sdk: Int): Entry? = try {
    val apps = JSONObject(String(manifest, Charsets.UTF_8)).getJSONArray("apps")
    (0 until apps.length()).map { apps.getJSONObject(it) }
      .filter { it.optString("platform", "android") == "android" && it.optString("package") == pkg }
      .filter { it.optLong("versionCode") > installed && it.optInt("minSdk", 1) <= sdk }
      .filter { it.optString("url").startsWith("https://") && HEX64.matches(it.optString("sha256")) && HEX64.matches(it.optString("signerSha256")) && it.optLong("size") > 0 }
      .maxByOrNull { it.getLong("versionCode") }
      ?.let { Entry(it.getLong("versionCode"), it.optString("versionName"), it.getString("url"), it.getString("sha256").lowercase(), it.getString("signerSha256").lowercase(), it.getLong("size"), it.optString("notes")) }
  } catch (_: Exception) { null }

  /** Compare the installed identity, the offered metadata and the downloaded archive. */
  fun requireIdentity(
    entry: Entry, packageName: String, archivePackage: String?, archiveVersion: Long,
    archiveSigners: () -> Set<String>, installedSigners: () -> Set<String>
  ) {
    check(archivePackage == packageName) { "wrong package" }
    check(archiveVersion == entry.versionCode) { "wrong version" }
    val have = archiveSigners()
    val mine = installedSigners()
    check(have.isNotEmpty() && have == setOf(entry.signerSha256) && have == mine) { "signer mismatch" }
  }

  fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
  fun sha256(b: ByteArray) = hex(MessageDigest.getInstance("SHA-256").digest(b))

  /** Downloaded file must match manifest size and sha256 exactly. */
  fun fileMatches(f: File, e: Entry): Boolean {
    if (f.length() != e.size) return false
    val md = MessageDigest.getInstance("SHA-256")
    f.inputStream().use { s -> val buf = ByteArray(64 * 1024); while (true) { val n = s.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
    return hex(md.digest()) == e.sha256
  }

  /** 1 min, 2, 4 ... capped at 6 h. [failures] >= 1. */
  fun backoffMs(failures: Int): Long = if (failures <= 0) 0 else minOf(MAX_BACKOFF_MS, MIN_BACKOFF_MS shl minOf(failures - 1, 20))
}

/** At most one holder at a time. */
class SingleFlight {
  private val on = AtomicBoolean(false)
  fun tryStart() = on.compareAndSet(false, true)
  fun finish() = on.set(false)
  val running get() = on.get()
}

class ReleaseUpdater(
  context: Context,
  /** Host hook: true while recording/streaming/ringing/unsaved game. The updater never offers, downloads or installs while true. */
  private val isBusy: () -> Boolean,
  /** Non-blocking "Update available" hint; show a card/banner and call [install] on tap. Main thread. */
  private val onOffer: (ReleaseLogic.Entry) -> Unit,
  /** Progress / error text for the card. Main thread. */
  private val onMessage: (String) -> Unit,
  /** Download percent 0..100 for the centre battery. Main thread. */
  private val onProgress: (Int) -> Unit = {},
) {
  private val ctx = context.applicationContext
  private val ui = Handler(Looper.getMainLooper())
  private val io = Executors.newSingleThreadExecutor()
  private val checkFlight = SingleFlight()
  private val dlFlight = SingleFlight()
  private val dir = File(ctx.cacheDir, "update")
  private val action = ctx.packageName + ".UPDATE_STATUS"
  @Volatile private var failures = 0
  @Volatile private var nextCheckAt = 0L
  @Volatile private var lastOkAt = 0L
  @Volatile private var offered: ReleaseLogic.Entry? = null
  @Volatile private var verifiedApk: File? = null
  private var foreground = false
  private var netCb: ConnectivityManager.NetworkCallback? = null
  private var statusRx: BroadcastReceiver? = null
  private val timer = object : Runnable { override fun run() { check(); ui.postDelayed(this, 6 * 3_600_000L) } }

  /** Host: call from onResume. Checks now, then every 6 h while foreground, and on network-available. */
  fun onResume() {
    if (foreground) return
    foreground = true
    registerStatusRx()
    check()
    ui.postDelayed(timer, 6 * 3_600_000L)
    runCatching {
      val cb = object : ConnectivityManager.NetworkCallback() { override fun onAvailable(network: Network) { ui.post { check() } } }
      ctx.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(cb); netCb = cb
    }
    offered?.let { if (!isBusy()) onOffer(it) }
  }

  /** Host: call from onPause. */
  fun onPause() {
    foreground = false
    ui.removeCallbacks(timer)
    netCb?.let { runCatching { ctx.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it) } }; netCb = null
    statusRx?.let { runCatching { ctx.unregisterReceiver(it) } }; statusRx = null
  }

  /** Check for a newer release. Safe to call often: single-flight, 5 min throttle after success, exponential backoff after failure. */
  fun check() {
    val now = System.currentTimeMillis()
    if (isBusy() || now < nextCheckAt || now - lastOkAt < 5 * 60_000L || !checkFlight.tryStart()) return
    io.execute {
      try {
        val manifest = fetch(ReleaseLogic.MANIFEST_URL, 256 * 1024)
        val sig = String(fetch(ReleaseLogic.SIG_URL, 4 * 1024), Charsets.US_ASCII)
        if (!ReleaseLogic.verify(manifest, sig)) throw IllegalStateException("bad signature")
        @Suppress("DEPRECATION") val installed = ctx.packageManager.getPackageInfo(ctx.packageName, 0).longVersionCode
        val e = ReleaseLogic.select(manifest, ctx.packageName, installed, Build.VERSION.SDK_INT)
        failures = 0; lastOkAt = System.currentTimeMillis(); offered = e
        if (e != null) ui.post { if (!isBusy()) onOffer(e) }
      } catch (_: Exception) {
        failures++; nextCheckAt = System.currentTimeMillis() + ReleaseLogic.backoffMs(failures)
      } finally { checkFlight.finish() }
    }
  }

  /** Call from the user's tap on the "Update available" card. Downloads (once), verifies, then installs via PackageInstaller. */
  fun install() {
    val e = offered ?: return
    if (isBusy()) { onMessage("Update waits until recording/streaming is finished"); return }
    verifiedApk?.takeIf { it.exists() }?.let { return startInstall(it) } // came back from the unknown-sources screen
    if (!dlFlight.tryStart()) return
    onMessage("Downloading update…")
    io.execute {
      var apk: File? = null
      try {
        dir.deleteRecursively(); dir.mkdirs() // any partial/stale file from an interrupted run is discarded
        apk = File(dir, "update-${e.versionCode}.apk")
        download(e.url, apk, e.size)
        if (!ReleaseLogic.fileMatches(apk, e)) throw IllegalStateException("download does not match the release (size/sha256)")
        checkArchive(apk, e)
        verifiedApk = apk
        ui.post { if (isBusy()) onMessage("Update ready; waits until recording/streaming is finished") else startInstall(apk) }
      } catch (ex: Exception) {
        apk?.delete(); verifiedApk = null
        ui.post { onMessage("Update failed: ${ex.message}") }
      } finally { dlFlight.finish() }
    }
  }

  // ---- internals

  private fun fetch(url: String, max: Int): ByteArray {
    val c = open(url)
    try { return c.inputStream.use { s -> val o = java.io.ByteArrayOutputStream(); val b = ByteArray(8192); while (true) { val n = s.read(b); if (n < 0) break; o.write(b, 0, n); if (o.size() > max) throw IllegalStateException("too large") }; o.toByteArray() } }
    finally { c.disconnect() }
  }

  private fun open(url: String): HttpURLConnection {
    require(url.startsWith("https://"))
    return (URL(url).openConnection() as HttpURLConnection).apply {
      connectTimeout = 15_000; readTimeout = 30_000; useCaches = false
      setRequestProperty("Cache-Control", "no-cache")
    }
  }

  private fun download(url: String, to: File, expected: Long) {
    val c = open(url)
    try {
      if (c.responseCode != 200) throw IllegalStateException("HTTP ${c.responseCode}")
      c.inputStream.use { i -> to.outputStream().use { o -> val b = ByteArray(64 * 1024); var total = 0L; var shown = -1
        while (true) { val n = i.read(b); if (n < 0) break; total += n; if (total > expected) throw IllegalStateException("larger than manifest size"); o.write(b, 0, n)
          val pc = (total * 100 / expected.coerceAtLeast(1)).toInt(); if (pc != shown) { shown = pc; ui.post { onProgress(pc) } } } } }
    } finally { c.disconnect() }
  }

  @Suppress("DEPRECATION")
  private fun signers(info: android.content.pm.PackageInfo): Set<String> =
    (info.signingInfo?.apkContentsSigners ?: emptyArray()).map { ReleaseLogic.sha256(it.toByteArray()) }.toSet()

  /** Same package, expected versionCode, and signer == manifest signerSha256 AND == the installed app's own signer. */
  @Suppress("DEPRECATION")
  private fun checkArchive(apk: File, e: ReleaseLogic.Entry) {
    val pm = ctx.packageManager
    val arch = pm.getPackageArchiveInfo(apk.path, PackageManager.GET_SIGNING_CERTIFICATES) ?: throw IllegalStateException("not a valid APK")
    ReleaseLogic.requireIdentity(e, ctx.packageName, arch.packageName, arch.longVersionCode,
      { signers(arch) }, { signers(pm.getPackageInfo(ctx.packageName, PackageManager.GET_SIGNING_CERTIFICATES)) })
  }

  private fun startInstall(apk: File) {
    if (!ctx.packageManager.canRequestPackageInstalls()) {
      onMessage("Allow installs from this app, then tap Update again")
      ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
      return
    }
    registerStatusRx()
    io.execute {
      try {
        val pi = ctx.packageManager.packageInstaller
        val id = pi.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(ctx.packageName) })
        pi.openSession(id).use { s ->
          apk.inputStream().use { i -> s.openWrite("update.apk", 0, apk.length()).use { o -> i.copyTo(o); s.fsync(o) } }
          val pending = android.app.PendingIntent.getBroadcast(ctx, id, Intent(action).setPackage(ctx.packageName), android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE)
          s.commit(pending.intentSender)
        }
      } catch (ex: Exception) { ui.post { onMessage("Install failed: ${ex.message}") } }
    }
  }

  private fun registerStatusRx() {
    if (statusRx != null) return
    val rx = object : BroadcastReceiver() {
      override fun onReceive(c: Context, i: Intent) {
        when (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)) {
          PackageInstaller.STATUS_PENDING_USER_ACTION -> @Suppress("DEPRECATION") (i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT))?.let { c.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
          PackageInstaller.STATUS_SUCCESS -> {}
          else -> { verifiedApk?.delete(); verifiedApk = null; onMessage("Install did not finish: ${i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "cancelled"}") }
        }
      }
    }
    if (Build.VERSION.SDK_INT >= 33) ctx.registerReceiver(rx, IntentFilter(action), Context.RECEIVER_NOT_EXPORTED) else ctx.registerReceiver(rx, IntentFilter(action))
    statusRx = rx
  }
}

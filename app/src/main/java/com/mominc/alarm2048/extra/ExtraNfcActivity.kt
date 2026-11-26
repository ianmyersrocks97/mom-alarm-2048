package com.mominc.alarm2048.extra

import android.app.Activity
import android.nfc.NfcAdapter
import android.nfc.Tag
import android.nfc.tech.Ndef
import android.os.Bundle
import android.view.WindowManager
import android.widget.TextView

/** Foreground reader mode. Reads UID + cached NDEF payload, stores/compares only a hash, writes nothing to the tag. */
class ExtraNfcActivity : Activity(), NfcAdapter.ReaderCallback {
  private lateinit var status: TextView
  private var nfc: NfcAdapter? = null

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    val enroll = intent.getStringExtra(ExtraProof.OCC) == null
    val (root, s) = ExtraProof.layout(this, if (enroll) "Tap the tag to enroll" else "Tap the tag to check in")
    status = s; setContentView(root)
    nfc = try { NfcAdapter.getDefaultAdapter(this) } catch (_: Throwable) { null }
    status.text = when { nfc == null -> "NFC isn't available on this phone"; nfc?.isEnabled != true -> "NFC is off. Turn it on in system settings."; else -> "Hold the tag to the back of the phone" }
  }

  override fun onResume() {
    super.onResume()
    try { nfc?.takeIf { it.isEnabled }?.enableReaderMode(this, this, NfcAdapter.FLAG_READER_NFC_A or NfcAdapter.FLAG_READER_NFC_B or NfcAdapter.FLAG_READER_NFC_F or NfcAdapter.FLAG_READER_NFC_V or NfcAdapter.FLAG_READER_NO_PLATFORM_SOUNDS, null) } catch (_: Throwable) {}
  }
  override fun onPause() { try { nfc?.disableReaderMode(this) } catch (_: Throwable) {}; super.onPause() }

  override fun onTagDiscovered(tag: Tag) {
    val uid = tag.id.joinToString("") { "%02x".format(it) }
    val ndef = try { Ndef.get(tag)?.cachedNdefMessage?.records?.joinToString("|") { String(it.payload, Charsets.ISO_8859_1) } ?: "" } catch (_: Throwable) { "" }
    val (msg, done) = ExtraProof.submit(this, "nfc", Enroll.nfc(uid, ndef))
    runOnUiThread { status.text = msg; if (done) status.postDelayed({ finish() }, 800) }
  }
}

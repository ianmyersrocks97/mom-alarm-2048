package com.mominc.alarm2048.extra

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Foreground camera scan (CameraX preview + ZXing core). Camera permission is asked here and nowhere else. Close always works. */
class ExtraScanActivity : ComponentActivity() {
  private lateinit var status: TextView
  private lateinit var preview: PreviewView
  private val exec = Executors.newSingleThreadExecutor()
  private val done = AtomicBoolean(false)
  private val reader = MultiFormatReader().apply { setHints(mapOf(DecodeHintType.TRY_HARDER to true)) }

  private val ask = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
    if (ok) start() else status.text = "Camera access was declined. Nothing else changed."
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    preview = PreviewView(this)
    val enroll = intent.getStringExtra(ExtraProof.OCC) == null
    val (root, s) = ExtraProof.layout(this, if (enroll) "Scan the code to enroll" else "Scan the code to check in", preview)
    status = s; setContentView(root)
    if (!packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) { status.text = "No camera on this phone"; return }
    if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) start() else ask.launch(Manifest.permission.CAMERA)
  }

  private fun start() {
    status.text = "Point the camera at the code"
    val f = ProcessCameraProvider.getInstance(this)
    f.addListener({
      try {
        val p = f.get()
        val pv = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
        val an = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
        an.setAnalyzer(exec) { img ->
          try {
            if (!done.get()) {
              val y = img.planes[0]; val w = img.width; val h = img.height
              val buf = y.buffer; val data = ByteArray(w * h)
              for (r in 0 until h) { buf.position(r * y.rowStride); buf.get(data, r * w, w) }
              val text = try { reader.decodeWithState(BinaryBitmap(HybridBinarizer(PlanarYUVLuminanceSource(data, w, h, 0, 0, w, h, false)))).text } catch (_: Exception) { null } finally { reader.reset() }
              if (text != null && done.compareAndSet(false, true)) {
                val (msg, fin) = ExtraProof.submit(this, "qr", Enroll.qr(text))
                runOnUiThread { status.text = msg; if (fin) status.postDelayed({ finish() }, 800) else done.set(false) }
              }
            }
          } finally { img.close() }
        }
        p.unbindAll()
        p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, an)
      } catch (e: Throwable) { status.text = "Camera error: ${e.javaClass.simpleName}" }
    }, ContextCompat.getMainExecutor(this))
  }

  override fun onDestroy() { exec.shutdown(); super.onDestroy() }
}

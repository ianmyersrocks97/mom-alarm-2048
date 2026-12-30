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

/** Foreground camera scan (CameraX preview + ZXing core). Camera permission is asked here and nowhere else. Close always works. */
class ExtraScanActivity : ComponentActivity() {
  private lateinit var status: TextView
  private lateinit var preview: PreviewView
  private val exec = Executors.newSingleThreadExecutor()
  private val gate = ScanGate()
  private val luma = LumaPlane()
  private var foreground = false
  private var provider: ProcessCameraProvider? = null
  private var analysis: ImageAnalysis? = null
  private var cameraPreview: Preview? = null
  private val closeAfterSuccess = Runnable { if (!isFinishing && !isDestroyed) finish() }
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
    if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) ask.launch(Manifest.permission.CAMERA)
  }

  override fun onResume() {
    super.onResume()
    foreground = true
    if (gate.accepted) finish() else start()
  }

  private fun start() {
    if (!foreground || isFinishing || isDestroyed || !packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_ANY)) return
    val epoch = gate.open(checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) ?: return
    status.text = "Point the camera at the code"
    val f = ProcessCameraProvider.getInstance(this)
    f.addListener({
      if (!gate.canRead(epoch) || isFinishing || isDestroyed) return@addListener
      try {
        val p = f.get()
        val pv = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
        val an = ImageAnalysis.Builder().setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build()
        provider = p
        analysis = an
        cameraPreview = pv
        an.setAnalyzer(exec) { img ->
          withScanFrame({ img.close() }) {
            if (!gate.canRead(epoch)) return@withScanFrame
            val plane = img.planes.firstOrNull() ?: return@withScanFrame
            val crop = img.cropRect
            if (!luma.copy(plane.buffer, plane.rowStride, plane.pixelStride, img.width, img.height,
                crop.left, crop.top, crop.right, crop.bottom, img.imageInfo.rotationDegrees)) return@withScanFrame
            val text = try {
              val source = PlanarYUVLuminanceSource(luma.bytes, luma.width, luma.height, 0, 0, luma.width, luma.height, false)
              reader.decodeWithState(BinaryBitmap(HybridBinarizer(source))).text
            } catch (_: Exception) { null } finally { reader.reset() }
            if (text != null && gate.queue(epoch)) {
              val proof = Enroll.qr(text)
              runOnUiThread {
                if (foreground && !isFinishing && !isDestroyed) gate.deliver(epoch) {
                  val (msg, accepted) = ExtraProof.submit(this, "qr", proof)
                  status.text = msg
                  if (accepted) status.postDelayed(closeAfterSuccess, 800)
                  accepted
                }
              }
            }
          }
        }
        p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, pv, an)
      } catch (e: Exception) {
        detach()
        status.text = "Camera error: ${e.javaClass.simpleName}"
      }
    }, ContextCompat.getMainExecutor(this))
  }

  private fun detach() {
    gate.close()
    analysis?.clearAnalyzer()
    val owned = listOfNotNull(analysis, cameraPreview)
    if (owned.isNotEmpty()) provider?.unbind(*owned.toTypedArray())
    analysis = null
    cameraPreview = null
    provider = null
    status.removeCallbacks(closeAfterSuccess)
  }

  override fun onPause() { foreground = false; detach(); super.onPause() }
  override fun onDestroy() { detach(); exec.shutdown(); super.onDestroy() }
}

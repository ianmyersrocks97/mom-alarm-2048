package com.mominc.alarm2048.extra

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.view.WindowManager
import android.widget.TextView

/**
 * Motion check-in: shake count (accelerometer, no permission) and, when steps > 0, a step target (step counter, ACTIVITY_RECOGNITION asked here only).
 * Missing hardware shows "unsupported" with Close; nothing is ever locked behind it. Verify proof strings: "shake:N" / "steps:N".
 */
class ExtraMotionActivity : Activity(), SensorEventListener {
  private lateinit var status: TextView
  private val shake = ShakeDetector()
  private var steps = 0
  private var base = -1f
  private var sm: SensorManager? = null
  private var finished = false
  private val target get() = intent.getIntExtra(ExtraProof.STEPS, 0)
  private val enroll get() = intent.getStringExtra(ExtraProof.OCC) == null

  override fun onCreate(b: Bundle?) {
    super.onCreate(b)
    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    val (root, s) = ExtraProof.layout(this, if (target > 0) "Walk $target steps to check in" else "Shake the phone to check in")
    status = s; setContentView(root)
    sm = getSystemService(SensorManager::class.java)
    if (target > 0 && checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(Manifest.permission.ACTIVITY_RECOGNITION), 1)
  }

  override fun onRequestPermissionsResult(code: Int, p: Array<out String>, r: IntArray) { if (r.firstOrNull() != PackageManager.PERMISSION_GRANTED) status.text = "Step access was declined. Close this screen; nothing is locked." else register() }
  override fun onResume() { super.onResume(); register() }
  override fun onPause() { sm?.unregisterListener(this); super.onPause() }

  private fun register() {
    val m = sm ?: return
    m.unregisterListener(this)
    val sensor = if (target > 0) (if (checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED) m.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) else return) else m.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    if (sensor == null) { status.text = "This phone has no ${if (target > 0) "step counter" else "motion sensor"} (unsupported). Close this screen; nothing is locked."; return }
    m.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME)
    status.text = if (target > 0) "0 / $target steps" else "0 shakes"
  }

  override fun onSensorChanged(e: SensorEvent) {
    if (finished) return
    if (e.sensor.type == Sensor.TYPE_STEP_COUNTER) {
      if (base < 0) base = e.values[0]
      steps = (e.values[0] - base).toInt(); status.text = "$steps / $target steps"
      if (steps >= target) done("steps:$steps")
    } else if (shake.onSample(e.timestamp / 1_000_000, e.values[0], e.values[1], e.values[2])) {
      status.text = "${shake.count} shakes"
      if (shake.count >= SHAKES) done("shake:${shake.count}")
    }
  }
  override fun onAccuracyChanged(s: Sensor?, a: Int) {}

  private fun done(proof: String) {
    finished = true
    if (enroll) { status.text = "Motion works on this phone"; setResult(RESULT_OK); status.postDelayed({ finish() }, 800); return }
    val (msg, fin) = ExtraProof.submit(this, "motion", proof)
    status.text = msg; if (fin) status.postDelayed({ finish() }, 800) else finished = false
  }

  companion object { const val SHAKES = 10 }
}

plugins { id("com.android.application") }

android {
  namespace = "com.mominc.alarm2048"
  compileSdk = 37
  defaultConfig {
    applicationId = "com.mominc.alarm2048"
    minSdk = 29
    targetSdk = 37
    versionCode = 8
    versionName = "0.8.0"
  }
  buildTypes {
    release {
      // Candidate only. Verify bridge, aliases, notifications and updates on-device
      // before changing the default. Release stays unsigned.
      val shrink = providers.gradleProperty("verifyAlarmShrink").orNull == "true"
      isMinifyEnabled = shrink
      isShrinkResources = shrink
      proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
    }
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

dependencies {
  implementation("androidx.webkit:webkit:1.14.0") // WebViewAssetLoader + origin-restricted WebMessageListener
  // extras:begin (lane A2: QR scan = ZXing core 3.5.3 Apache-2.0 + CameraX 1.4.2 Apache-2.0)
  implementation("com.google.zxing:core:3.5.3")
  implementation("androidx.camera:camera-camera2:1.4.2")
  implementation("androidx.camera:camera-lifecycle:1.4.2")
  implementation("androidx.camera:camera-view:1.4.2")
  implementation("androidx.activity:activity:1.9.3") // ComponentActivity (LifecycleOwner for CameraX), Apache-2.0
  // extras:end
  testImplementation("junit:junit:4.13.2")
  testImplementation("org.json:json:20231013")
}

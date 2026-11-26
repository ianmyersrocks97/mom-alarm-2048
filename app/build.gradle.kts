plugins { id("com.android.application") }

android {
  namespace = "com.mominc.alarm2048"
  compileSdk = 37
  defaultConfig {
    applicationId = "com.mominc.alarm2048"
    minSdk = 29
    targetSdk = 37
    versionCode = 3
    versionName = "0.3.0"
  }
  buildTypes {
    release { isMinifyEnabled = false } // unsigned; release signing unresolved, see docs/BUILD.md
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
}

dependencies {
  implementation("androidx.webkit:webkit:1.14.0") // WebViewAssetLoader + origin-restricted WebMessageListener
  testImplementation("junit:junit:4.13.2")
  testImplementation("org.json:json:20231013")
}

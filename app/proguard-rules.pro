# Components and launcher targets are retained by the generated AAPT rules.
# The origin-restricted WebMessageListener is a compiled AndroidX callback.
# Keep that interface method for the release experiment without broadly retaining Kotlin.
-keepclassmembers class * implements androidx.webkit.WebViewCompat$WebMessageListener {
    public void onPostMessage(...);
}

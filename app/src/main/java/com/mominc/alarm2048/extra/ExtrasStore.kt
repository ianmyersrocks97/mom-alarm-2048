package com.mominc.alarm2048.extra

import android.content.Context
import android.content.SharedPreferences

/** The adapters' own small prefs file (never the alarm state). Webhook token is app-private plaintext; see docs/ADAPTERS.md. */
object ExtrasStore {
  fun p(c: Context): SharedPreferences = c.applicationContext.getSharedPreferences("extra_prefs", Context.MODE_PRIVATE)
  fun get(c: Context, k: String): String? = p(c).getString(k, null)
  fun put(c: Context, k: String, v: String?) = p(c).edit().apply { if (v == null) remove(k) else putString(k, v) }.apply()
  fun flag(c: Context, k: String) = p(c).getBoolean(k, false)
  fun setFlag(c: Context, k: String, v: Boolean) = p(c).edit().putBoolean(k, v).apply()
}

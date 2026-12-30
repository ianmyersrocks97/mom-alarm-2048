package com.mominc.alarm2048

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64

class ReleaseUpdaterTest {
  private val h64 = "ab".repeat(32)
  private fun manifest(vararg apps: String) = """{"schema":1,"apps":[${apps.joinToString(",")}]}""".toByteArray()
  private fun app(code: Int, pkg: String = "com.mominc.alarm2048", min: Int = 26, sha: String = h64, platform: String = "android") =
    """{"id":"alarm","platform":"$platform","package":"$pkg","versionCode":$code,"versionName":"v$code","minSdk":$min,"url":"https://x/a.apk","sha256":"$sha","signerSha256":"$h64","size":10}"""

  @Test fun offersOnlyANewerCompatibleEntryForThisPackage() {
    val m = manifest(app(3), app(4), app(9, pkg = "other.app"), app(8, min = 40), app(7, platform = "pwa"), app(6, sha = "zz"))
    assertEquals(4L, ReleaseLogic.select(m, "com.mominc.alarm2048", 2, 35)!!.versionCode) // highest valid one; other package, minSdk 40, pwa and bad sha are skipped
    assertNull(ReleaseLogic.select(m, "com.mominc.alarm2048", 4, 35)) // installed 4 = current
    assertNull(ReleaseLogic.select("{bad".toByteArray(), "com.mominc.alarm2048", 1, 35))
  }

  @Test fun rejectsForeignPackageOlderReleasesAndMismatchedSignerSets() {
    val pkg = "com.mominc.alarm2048"
    val other = "b".repeat(64)
    assertNotEquals(other, h64)
    assertNull(ReleaseLogic.select(manifest(app(7), app(8), app(9, "different.app")), pkg, 8, 37))
    val entry = ReleaseLogic.select(manifest(app(9)), pkg, 8, 37)!!
    val valid = setOf(h64)
    fun verify(name: String = pkg, code: Long = 9, archive: Set<String> = valid, installed: Set<String> = valid) =
      ReleaseLogic.requireIdentity(entry, pkg, name, code, { archive }, { installed })
    verify()
    assertThrows(IllegalStateException::class.java) { verify(name = "different.app") }
    assertThrows(IllegalStateException::class.java) { verify(code = 8) }
    assertThrows(IllegalStateException::class.java) { verify(code = 10) }
    assertThrows(IllegalStateException::class.java) { verify(archive = emptySet()) }
    assertThrows(IllegalStateException::class.java) { verify(installed = setOf(other)) }
    assertThrows(IllegalStateException::class.java) { verify(archive = setOf(other), installed = setOf(other)) }
    assertThrows(IllegalStateException::class.java) { verify(archive = valid + other, installed = valid + other) }
  }

  @Test fun signatureIsCheckedOverTheRawBytes() {
    val kp = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()
    val m = manifest(app(4))
    val sig = Base64.getEncoder().encodeToString(Signature.getInstance("SHA256withECDSA").run { initSign(kp.private); update(m); sign() })
    val pub = Base64.getEncoder().encodeToString(kp.public.encoded)
    assertTrue(ReleaseLogic.verify(m, sig, pub))
    assertFalse(ReleaseLogic.verify(m + " ".toByteArray(), sig, pub)) // any byte changed
    assertFalse(ReleaseLogic.verify(m, "not-base64!", pub))
    assertFalse(ReleaseLogic.verify(m, sig)) // not signed by the embedded release key
  }

  @Test fun backoffDoublesFromOneMinuteAndCapsAtSixHours() {
    assertEquals(0L, ReleaseLogic.backoffMs(0))
    assertEquals(listOf(60_000L, 120_000L, 240_000L), (1..3).map { ReleaseLogic.backoffMs(it) })
    assertEquals(6 * 3_600_000L, ReleaseLogic.backoffMs(40))
  }

  @Test fun singleFlightAllowsOneHolder() {
    val f = SingleFlight()
    assertTrue(f.tryStart()); assertFalse(f.tryStart()); f.finish(); assertTrue(f.tryStart())
  }
}

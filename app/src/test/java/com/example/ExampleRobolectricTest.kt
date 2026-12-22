package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertTrue("Expected non-blank app_name", appName.isNotBlank())
  }

  @Test
  fun `parses structured Gemini currency JSON cleanly`() {
    val raw = """
      {
        "kind": "CURRENCY_NOTE",
        "isIndianCurrency": true,
        "denominationInr": 500,
        "confidence": "HIGH",
        "noteDetail": "Stone grey, Red Fort motif, 500 visible",
        "spokenSummary": "यह 500 रुपये का नोट है।",
        "transliteratedSummary": "Yeh 500 rupaye ka note hai."
      }
    """.trimIndent()
    val res = com.example.pathsense.vision.GeminiVisionClient.parseJsonForTest(raw)
    assertTrue(res.isIndianCurrency)
    org.junit.Assert.assertEquals(500, res.denominationInr)
    org.junit.Assert.assertEquals("HIGH", res.confidence)
    org.junit.Assert.assertEquals("Yeh 500 rupaye ka note hai.", res.transliteratedSummary)
  }

  @Test
  fun `parses unclear Gemini response without defaulting to 500`() {
    val raw = """
      {
        "kind": "UNCLEAR",
        "isIndianCurrency": false,
        "denominationInr": 0,
        "confidence": "LOW",
        "noteDetail": "Too blurry to confirm digits",
        "spokenSummary": "Unable to read note clearly.",
        "transliteratedSummary": "Unable to read note clearly."
      }
    """.trimIndent()
    val res = com.example.pathsense.vision.GeminiVisionClient.parseJsonForTest(raw)
    org.junit.Assert.assertFalse(res.isIndianCurrency)
    org.junit.Assert.assertEquals(0, res.denominationInr)
    org.junit.Assert.assertEquals("LOW", res.confidence)
  }

  @Test
  fun `parses Gemini condition audit JSON fields cleanly`() {
    val raw = """
      {
        "kind": "CURRENCY_NOTE",
        "isIndianCurrency": true,
        "denominationInr": 200,
        "confidence": "HIGH",
        "noteDetail": "Bright orange-yellow, Sanchi Stupa, tape along right edge",
        "conditionRating": "TAPED_OR_DAMAGED",
        "wearScore": 48,
        "tapeDetected": true,
        "tearDetected": false,
        "creaseDetected": true,
        "stainOrInkDetected": false,
        "lightingWarning": "Mild glare on glossy tape strip.",
        "detailedReport": "Bright orange-yellow ₹200 note with clear adhesive tape patch on mid-right edge and vertical center fold.",
        "spokenSummary": "This is a 200 rupee note with visible tape on the right edge.",
        "transliteratedSummary": "This is a 200 rupee note with visible tape on the right edge."
      }
    """.trimIndent()
    val res = com.example.pathsense.vision.GeminiVisionClient.parseJsonForTest(raw)
    assertTrue(res.tapeDetected)
    assertTrue(res.creaseDetected)
    org.junit.Assert.assertEquals("TAPED_OR_DAMAGED", res.conditionRating)
    org.junit.Assert.assertEquals(48, res.wearScore)
    assertTrue(res.detailedReport.contains("adhesive tape"))
  }

  @Test
  fun `offline pack manifest targets 2 to 3 GB modular budget`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val json = context.assets.open("offline_pack_manifest.json").bufferedReader().use { it.readText() }
    val packs = com.example.pathsense.packs.OfflinePackManager.parseManifestJson(json)
    org.junit.Assert.assertEquals(6, packs.size)
    val totalBytes = packs.sumOf { it.sizeBytes }
    assertTrue("Expected total bytes in 2..3.2 GB, got $totalBytes", totalBytes in 2_000_000_000L..3_200_000_000L)
    assertTrue(packs.all { it.chunks.isNotEmpty() })
  }

  @Test
  fun `formatBytes formats bytes KB MB GB accurately`() {
    org.junit.Assert.assertEquals("512 B", com.example.pathsense.packs.OfflinePackManager.formatBytes(512L))
    org.junit.Assert.assertEquals("2 KB", com.example.pathsense.packs.OfflinePackManager.formatBytes(2048L))
    org.junit.Assert.assertEquals("2.0 MB", com.example.pathsense.packs.OfflinePackManager.formatBytes(2L * 1024L * 1024L))
    org.junit.Assert.assertEquals("2.50 GB", com.example.pathsense.packs.OfflinePackManager.formatBytes((2.5 * 1024 * 1024 * 1024).toLong()))
  }

  @Test
  fun `offline note audit pipeline returns structured report for synthetic frame`() {
    val w = 320
    val h = 140
    val pixels = IntArray(w * h)
    for (y in 0 until h) {
      for (x in 0 until w) {
        val color = when {
          // High-gloss tape patch on right
          x in 220..285 && y in 25..115 -> android.graphics.Color.rgb(245, 245, 242)
          // Crisp printed numeral-like bars (raises sharpness above blur gate)
          x in 40..150 && y in 20..120 && ((x / 6) % 2 == 0) -> android.graphics.Color.rgb(72, 76, 68)
          x in 40..150 && y in 20..120 -> android.graphics.Color.rgb(198, 200, 186)
          // Stone-grey base typical of ₹500
          else -> android.graphics.Color.rgb(138, 140, 128)
        }
        pixels[y * w + x] = color
      }
    }
    val bmp = android.graphics.Bitmap.createBitmap(pixels, w, h, android.graphics.Bitmap.Config.ARGB_8888)

    val report = kotlinx.coroutines.runBlocking {
      com.example.pathsense.vision.OfflineNoteAuditPipeline.inspectBitmap(
        bitmap = bmp,
        language = com.example.pathsense.model.AppLanguage.ENGLISH,
        enhancedPackInstalled = false
      )
    }
    bmp.recycle()
    assertTrue("Expected non-blank formattedReport", report.formattedReport.isNotBlank())
    assertTrue("Expected wearScore in 0..100", report.wearScore in 0..100)
    assertTrue("Expected spokenSummary non-blank", report.spokenSummary.isNotBlank())
    assertTrue("Expected topCandidates non-empty", report.topCandidates.isNotEmpty())
  }

  @Test
  fun `offline note audit flags dark blurry frames honestly`() {
    val w = 160
    val h = 90
    val pixels = IntArray(w * h) { android.graphics.Color.rgb(10, 10, 12) }
    val bmp = android.graphics.Bitmap.createBitmap(pixels, w, h, android.graphics.Bitmap.Config.ARGB_8888)
    val report = kotlinx.coroutines.runBlocking {
      com.example.pathsense.vision.OfflineNoteAuditPipeline.inspectBitmap(
        bitmap = bmp,
        language = com.example.pathsense.model.AppLanguage.ENGLISH
      )
    }
    bmp.recycle()
    org.junit.Assert.assertFalse(report.isCurrencyCandidate)
    assertTrue("Expected lighting warning", report.quality.warnings.isNotEmpty())
  }
}

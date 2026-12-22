// SPDX-License-Identifier: Apache-2.0
package com.faceproof

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TFLiteEngineTest {

  /** Components of the pre-recalibration formula, for comparison in tests. */
  private data class LegacyQualityComponents(
    val meanBrightness: Double,
    val exposure: Double,
    val sharpness: Double,
    val quality: Double
  )

  /**
   * The pre-recalibration formula, kept only in tests so exposure and
   * sharpness can be printed separately for the dim-light regression.
   * Production scoring uses only the recalibrated formula.
   */
  private fun legacyQualityComponents(
    pixels: IntArray,
    width: Int,
    height: Int
  ): LegacyQualityComponents {
    val luma = DoubleArray(width * height) {
      val pixel = pixels[it]
      0.299 * ((pixel shr 16) and 0xFF) +
        0.587 * ((pixel shr 8) and 0xFF) +
        0.114 * (pixel and 0xFF)
    }
    var brightnessSum = 0.0
    var laplacianSum = 0.0
    var count = 0
    for (y in 1 until height - 1) {
      for (x in 1 until width - 1) {
        val i = y * width + x
        brightnessSum += luma[i]
        val laplacian = 4 * luma[i] - luma[i - width] - luma[i + width] -
          luma[i - 1] - luma[i + 1]
        laplacianSum += laplacian * laplacian
        count++
      }
    }
    val meanBrightness = brightnessSum / count
    val variance = laplacianSum / count
    val exposure = if (meanBrightness < 40 || meanBrightness > 220) {
      0.2
    } else {
      1.0 - kotlin.math.abs(meanBrightness - 130.0) / 130.0
    }
    val sharpness = variance / (variance + 500.0)
    val quality = (0.5 * sharpness + 0.5 * exposure).coerceIn(0.0, 1.0)
    return LegacyQualityComponents(meanBrightness, exposure, sharpness, quality)
  }

  /** ARGB pixels of a synthetic image, from a luma value per pixel. */
  private fun pixels(width: Int, height: Int, lumaAt: (x: Int, y: Int) -> Int): IntArray {
    return IntArray(width * height) { i ->
      val v = lumaAt(i % width, i / width).coerceIn(0, 255)
      (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    }
  }

  @Test
  fun sharpPatternPasses() {
    // Blocks have edges at native, 2x and 4x scales, like facial detail.
    val sharp = pixels(64, 64) { x, y -> 87 + ((x / 4 + y / 4) % 2) * 60 }
    assertTrue(TFLiteEngine.scoreQualityPixels(sharp, 64, 64) >= 0.5f)
  }

  @Test
  fun smoothPatternFails() {
    // A smooth gradient has no edges, so sharpness is near 0. This is what
    // a blurred face region looks like to the score.
    val smooth = pixels(126, 126) { x, _ -> 90 + x * 54 / 125 }
    assertTrue(TFLiteEngine.scoreQualityPixels(smooth, 126, 126) < 0.5f)
  }

  @Test
  fun blurredScoresBelowSharp() {
    val sharp = pixels(64, 64) { x, y -> 87 + ((x / 4 + y / 4) % 2) * 60 }
    val smooth = pixels(126, 126) { x, _ -> 90 + x * 54 / 125 }
    assertTrue(
      TFLiteEngine.scoreQualityPixels(smooth, 126, 126) <
        TFLiteEngine.scoreQualityPixels(sharp, 64, 64)
    )
  }

  @Test
  fun darkLowContrastComponents() {
    // Face-sized (126 px) dark, low-contrast region, mean luma about 35.
    // Prints exposure and sharpness separately for the dim-light
    // regression: under the old formula exposure is pinned to 0.2 by the
    // mean < 40 cliff, so quality is about 0.22 however usable the face.
    val dark = pixels(126, 126) { x, y -> 30 + ((x / 4 + y / 4) % 2) * 10 }
    val old = legacyQualityComponents(dark, 126, 126)
    val new = TFLiteEngine.analyzeQualityPixels(dark, 126, 126)
    println(
      "dark low-contrast: mean=${old.meanBrightness} " +
        "old exposure=${old.exposure} sharpness=${old.sharpness} quality=${old.quality}; " +
        "new exposure=${new.exposure} sharpness=${new.sharpness} quality=${new.quality}"
    )
    assertEquals(0.2, old.exposure, 0.001)
    assertTrue(old.quality < 0.5)
    assertTrue(new.quality >= 0.5)

    // The other way to reach about 0.20: mean about 50 (no cliff) with
    // very low sharpness, as ISP denoising of dim skin would produce.
    val soft = pixels(126, 126) { x, y -> 47 + ((x / 8 + y / 8) % 2) * 6 }
    val oldSoft = legacyQualityComponents(soft, 126, 126)
    val newSoft = TFLiteEngine.analyzeQualityPixels(soft, 126, 126)
    println(
      "mean-50 soft: mean=${oldSoft.meanBrightness} " +
        "old exposure=${oldSoft.exposure} sharpness=${oldSoft.sharpness} quality=${oldSoft.quality}; " +
        "new exposure=${newSoft.exposure} sharpness=${newSoft.sharpness} quality=${newSoft.quality}"
    )
    assertEquals(0.385, oldSoft.exposure, 0.01)
    assertTrue(oldSoft.sharpness < 0.1)
    assertTrue(oldSoft.quality < 0.5)
    // This case is constructed from an assumption about ISP denoising, so
    // do not assert it clears 0.5: only that the new score beats the old
    // by a clear margin. The printed value is not evidence either way.
    assertTrue(newSoft.quality > oldSoft.quality + 0.2)
  }

  @Test
  fun sharpDimRegionPasses() {
    val dim = pixels(126, 126) { x, y -> 20 + ((x / 4 + y / 4) % 2) * 30 }
    assertTrue(TFLiteEngine.scoreQualityPixels(dim, 126, 126) >= 0.5f)
  }

  @Test
  fun darkNoiseFails() {
    // Pixel-scale noise has native Laplacian variance but averages away
    // at 2x/4x, so the minimum across scales rejects it.
    val noise = pixels(126, 126) { x, y -> 35 + ((x * 37 + y * 17) % 11) - 5 }
    assertTrue(TFLiteEngine.scoreQualityPixels(noise, 126, 126) < 0.5f)
  }

  @Test
  fun veryDarkRegionFails() {
    val dark = pixels(126, 126) { _, _ -> 10 }
    assertEquals(0f, TFLiteEngine.scoreQualityPixels(dark, 126, 126), 0f)
  }

  @Test
  fun veryBrightRegionFails() {
    val bright = pixels(126, 126) { _, _ -> 250 }
    assertEquals(0f, TFLiteEngine.scoreQualityPixels(bright, 126, 126), 0f)
  }

  @Test
  fun exposurePlateauBoundaries() {
    // Flat regions have sharpness 0, so exposure is read off directly.
    fun exposureAt(mean: Int): Double {
      val flat = pixels(64, 64) { _, _ -> mean }
      return TFLiteEngine.analyzeQualityPixels(flat, 64, 64).exposure
    }
    assertEquals(0.50, exposureAt(20), 0.001)
    assertEquals(0.55, exposureAt(30), 0.001)
    assertEquals(0.80, exposureAt(60), 0.001)
    assertEquals(0.80, exposureAt(180), 0.001)
    assertEquals(0.65, exposureAt(220), 0.001)
    assertEquals(0.50, exposureAt(240), 0.001)
    assertEquals(0.0, exposureAt(19), 0.0)
    assertEquals(0.0, exposureAt(241), 0.0)
  }

  @Test
  fun goldenParityWithPython() {
    // Golden values from ml_prep/calibrate_threshold.py quality_components
    // on the same deterministic arrays (no RNG). This covers the pure
    // pixel formula only; Bitmap/PIL scaling is not JVM-testable.
    val a = pixels(64, 64) { x, y -> 40 + ((x * 3 + y * 5) % 50) }
    val ca = TFLiteEngine.analyzeQualityPixels(a, 64, 64)
    assertEquals(64.516, ca.meanBrightness, 0.001)
    assertEquals(0.770, ca.sharpness, 0.001)
    assertEquals(0.785, ca.quality, 0.001)
    val b = pixels(48, 48) { x, y -> 25 + ((x * x + y * 7) % 40) }
    val cb = TFLiteEngine.analyzeQualityPixels(b, 48, 48)
    assertEquals(44.616, cb.meanBrightness, 0.001)
    assertEquals(0.289, cb.sharpness, 0.001)
    assertEquals(0.480, cb.quality, 0.001)
  }

  @Test
  fun tooSmallToScoreFailsClosed() {
    val tiny = pixels(2, 2) { _, _ -> 128 }
    assertEquals(0f, TFLiteEngine.scoreQualityPixels(tiny, 2, 2), 0f)
  }

  @Test
  fun minimumSizeBoundary() {
    // Below 12 px the 4x plane has no interior pixel, so scoring fails
    // closed. At 12 px it is scored (the 4x plane is then 3x3, a single
    // interior sample, so scores near this size are noisy; see
    // docs/BENCHMARKS.md).
    val sharp11 = pixels(11, 11) { x, y -> 87 + ((x / 4 + y / 4) % 2) * 60 }
    assertEquals(0f, TFLiteEngine.scoreQualityPixels(sharp11, 11, 11), 0f)
    val sharp12 = pixels(12, 12) { x, y -> 87 + ((x / 4 + y / 4) % 2) * 60 }
    val components = TFLiteEngine.analyzeQualityPixels(sharp12, 12, 12)
    assertTrue(components.meanBrightness > 0.0)
    assertTrue(components.quality > 0.0)
    // Either dimension below the minimum fails closed.
    val narrow = pixels(11, 64) { x, y -> 87 + ((x / 4 + y / 4) % 2) * 60 }
    assertEquals(0f, TFLiteEngine.scoreQualityPixels(narrow, 11, 64), 0f)
  }

  @Test
  fun faceRegionAddsMargin() {
    // Box (0.4, 0.4, 0.2, 0.2) on a 1000x800 frame, 10% margin each side.
    val rect = TFLiteEngine.faceRegionRect(FaceBox(0.4f, 0.4f, 0.2f, 0.2f), 1000, 800)
    assertArrayEquals(intArrayOf(380, 304, 620, 496), rect)
  }

  @Test
  fun faceRegionClampsToFrame() {
    // A box in the corner: the margin would run off the frame on two sides.
    val rect = TFLiteEngine.faceRegionRect(FaceBox(0f, 0f, 0.1f, 0.1f), 1000, 800)
    assertArrayEquals(intArrayOf(0, 0, 110, 88), rect)
    // A box covering the whole frame stays the whole frame.
    val full = TFLiteEngine.faceRegionRect(FaceBox(0f, 0f, 1f, 1f), 720, 720)
    assertArrayEquals(intArrayOf(0, 0, 720, 720), full)
  }

  @Test
  fun faceRegionContainsTheBox() {
    val box = FaceBox(0.3f, 0.2f, 0.25f, 0.4f)
    val rect = TFLiteEngine.faceRegionRect(box, 640, 480)
    assertTrue(rect[0] <= (box.nx * 640).toInt())
    assertTrue(rect[1] <= (box.ny * 480).toInt())
    assertTrue(rect[2] >= ((box.nx + box.nw) * 640).toInt())
    assertTrue(rect[3] >= ((box.ny + box.nh) * 480).toInt())
  }
}

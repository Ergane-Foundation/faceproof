// SPDX-License-Identifier: Apache-2.0
package com.faceproof

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TFLiteEngineTest {

  /** ARGB pixels of a synthetic image, from a luma value per pixel. */
  private fun pixels(width: Int, height: Int, lumaAt: (x: Int, y: Int) -> Int): IntArray {
    return IntArray(width * height) { i ->
      val v = lumaAt(i % width, i / width).coerceIn(0, 255)
      (0xFF shl 24) or (v shl 16) or (v shl 8) or v
    }
  }

  @Test
  fun sharpPatternPasses() {
    // A checkerboard has strong edges: sharpness near 1, exposure near 1.
    val sharp = pixels(16, 16) { x, y -> if ((x + y) % 2 == 0) 255 else 0 }
    assertTrue(TFLiteEngine.scoreQualityPixels(sharp, 16, 16) >= 0.5f)
  }

  @Test
  fun smoothPatternFails() {
    // A smooth gradient has no edges, so sharpness is near 0 and the score
    // is about half the exposure alone: just below the 0.5 cutoff. This is
    // what a blurred face region looks like to the score.
    val smooth = pixels(16, 16) { x, _ -> x * 255 / 15 }
    assertTrue(TFLiteEngine.scoreQualityPixels(smooth, 16, 16) < 0.5f)
  }

  @Test
  fun blurredScoresBelowSharp() {
    val sharp = pixels(16, 16) { x, y -> if ((x + y) % 2 == 0) 255 else 0 }
    val smooth = pixels(16, 16) { x, _ -> x * 255 / 15 }
    assertTrue(
      TFLiteEngine.scoreQualityPixels(smooth, 16, 16) <
        TFLiteEngine.scoreQualityPixels(sharp, 16, 16)
    )
  }

  @Test
  fun veryDarkRegionFails() {
    val dark = pixels(16, 16) { _, _ -> 10 }
    assertEquals(0.1f, TFLiteEngine.scoreQualityPixels(dark, 16, 16), 0.02f)
  }

  @Test
  fun veryBrightRegionFails() {
    val bright = pixels(16, 16) { _, _ -> 250 }
    assertEquals(0.1f, TFLiteEngine.scoreQualityPixels(bright, 16, 16), 0.02f)
  }

  @Test
  fun tooSmallToScoreFailsClosed() {
    val tiny = pixels(2, 2) { _, _ -> 128 }
    assertEquals(0f, TFLiteEngine.scoreQualityPixels(tiny, 2, 2), 0f)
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

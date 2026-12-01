// SPDX-License-Identifier: Apache-2.0
package com.faceproof

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.Tensor
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Face embedding with MobileFaceNet, plus the face alignment and frame-quality
 * checks that run before it.
 *
 * The bundled model is float32 with a 112x112 RGB input and a 192-value output.
 * Input and output shapes and types are read from the model, so a different
 * MobileFaceNet export (other output size, int8 quantized) also works; stored
 * templates from another model are then ignored by the size check in [EmbeddingMath.cosine].
 *
 * Not thread-safe: callers serialize access.
 */
internal class TFLiteEngine(assets: AssetManager) : Closeable {
  private val interpreter = Interpreter(
    ModelAssets.load(assets, ModelAssets.MOBILEFACENET),
    ModelAssets.interpreterOptions()
  )

  /** Duration of the last [embed] model run, in milliseconds. */
  var lastInferenceMs: Long = 0L
    private set

  /**
   * Warps the face into the 112x112 layout the model was trained on, using the
   * eyes, nose and mouth keypoints (see [FaceAligner]). Returns null if the
   * keypoints are missing or degenerate.
   */
  fun alignFace(bitmap: Bitmap, face: FaceDetection): Bitmap? {
    if (face.keypoints.size < 8) return null
    val w = bitmap.width
    val h = bitmap.height
    // The first four keypoints, in pixels: right eye, left eye, nose tip, mouth center.
    val points = FloatArray(8) { i -> face.keypoints[i] * if (i % 2 == 0) w else h }
    val t = FaceAligner.similarity(points) ?: return null
    val matrix = Matrix().apply { setValues(floatArrayOf(t[0], t[1], t[2], t[3], t[4], t[5], 0f, 0f, 1f)) }
    val aligned = Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
    Canvas(aligned).drawBitmap(bitmap, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
    return aligned
  }

  /** Returns the L2-normalized embedding of an aligned face from [alignFace]. */
  fun embed(faceCrop: Bitmap): FloatArray {
    val inputTensor = interpreter.getInputTensor(0)
    val outputTensor = interpreter.getOutputTensor(0)
    val outDim = outputTensor.shape().last()
    val input = toInputBuffer(faceCrop, inputTensor)

    val start = System.nanoTime()
    val raw = if (outputTensor.dataType() == DataType.FLOAT32) {
      val out = Array(1) { FloatArray(outDim) }
      interpreter.run(input, out)
      out[0]
    } else {
      // Quantized output: real = (q - zeroPoint) * scale.
      val out = Array(1) { ByteArray(outDim) }
      interpreter.run(input, out)
      val q = outputTensor.quantizationParams()
      val unsigned = outputTensor.dataType() == DataType.UINT8
      FloatArray(outDim) { i ->
        val v = if (unsigned) out[0][i].toInt() and 0xFF else out[0][i].toInt()
        (v - q.zeroPoint) * q.scale
      }
    }
    lastInferenceMs = (System.nanoTime() - start) / 1_000_000
    return EmbeddingMath.l2Normalize(raw)
  }

  /** Pixels scaled to [-1, 1], then quantized if the model input is int8 or uint8. */
  private fun toInputBuffer(bitmap: Bitmap, tensor: Tensor): ByteBuffer {
    val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
    bitmap.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)

    if (tensor.dataType() == DataType.FLOAT32) {
      val buffer = ByteBuffer.allocateDirect(4 * pixels.size * 3).order(ByteOrder.nativeOrder())
      for (p in pixels) {
        buffer.putFloat(((p shr 16) and 0xFF) / 127.5f - 1f)
        buffer.putFloat(((p shr 8) and 0xFF) / 127.5f - 1f)
        buffer.putFloat((p and 0xFF) / 127.5f - 1f)
      }
      return buffer.rewind() as ByteBuffer
    }

    val q = tensor.quantizationParams()
    val unsigned = tensor.dataType() == DataType.UINT8
    val buffer = ByteBuffer.allocateDirect(pixels.size * 3).order(ByteOrder.nativeOrder())
    for (p in pixels) {
      for (channel in intArrayOf((p shr 16) and 0xFF, (p shr 8) and 0xFF, p and 0xFF)) {
        val quantized = ((channel / 127.5f - 1f) / q.scale + q.zeroPoint).roundToInt()
        buffer.put((if (unsigned) quantized.coerceIn(0, 255) else quantized.coerceIn(-128, 127)).toByte())
      }
    }
    return buffer.rewind() as ByteBuffer
  }

  /**
   * The face box region of [bitmap], expanded by [FACE_REGION_MARGIN] of the
   * box size on each side and clamped to the frame. The margin keeps a little
   * context around the face; the box itself keeps the real pixel detail, so
   * the sharpness part is measured on the face as captured, unlike the
   * 112x112 aligned crop, which is downscaled and resampled and so smooths
   * the sharpness numbers away.
   */
  fun cropFaceRegion(bitmap: Bitmap, face: FaceDetection): Bitmap {
    val rect = faceRegionRect(face.box, bitmap.width, bitmap.height)
    val width = rect[2] - rect[0]
    val height = rect[3] - rect[1]
    // A degenerate box cannot be cropped; score the whole frame instead.
    if (width < 1 || height < 1) return bitmap
    return Bitmap.createBitmap(bitmap, rect[0], rect[1], width, height)
  }

  /**
   * Quality from 0 to 1: the mean of a sharpness score (variance of the
   * Laplacian, low for blurred frames) and an exposure score (penalizes very
   * dark or very bright frames).
   *
   * Scored on the face region from [cropFaceRegion], not the whole frame: a
   * dark background must not lower the score of a well-lit face. The score
   * stays in 0..1, so the `minQuality` cutoff does not change.
   *
   * The input is only shrunk, never enlarged: an image smaller than 256 px
   * on its longest side is scored at its own size. Enlarging a small face
   * crop blurs it and drops the sharpness part even in good light, so
   * scoring the face region at a fixed 256 px would fail images the
   * whole-frame score passed (see ml_prep/compare_quality.py).
   */
  fun scoreQuality(bitmap: Bitmap): Float {
    val scaled = scaledForQuality(bitmap)
    val pixels = IntArray(scaled.width * scaled.height)
    scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
    val result = scoreQualityPixels(pixels, scaled.width, scaled.height)
    if (scaled !== bitmap) scaled.recycle()
    return result
  }

  /** Scales [bitmap] down so its longest side is at most [QUALITY_SIZE]. */
  private fun scaledForQuality(bitmap: Bitmap): Bitmap {
    val longest = maxOf(bitmap.width, bitmap.height)
    if (longest <= QUALITY_SIZE) return bitmap
    val scale = QUALITY_SIZE.toFloat() / longest
    return Bitmap.createScaledBitmap(
      bitmap,
      (bitmap.width * scale).roundToInt().coerceAtLeast(1),
      (bitmap.height * scale).roundToInt().coerceAtLeast(1),
      true
    )
  }

  override fun close() {
    interpreter.close()
  }

  companion object {
    const val INPUT_SIZE = FaceAligner.SIZE
    private const val QUALITY_SIZE = 256

    /** Fraction of the face box size added on each side of the quality region. */
    const val FACE_REGION_MARGIN = 0.1f

    /**
     * The quality math on ARGB pixels, row-major, with no Android types, so
     * it is unit-tested on the JVM (see TFLiteEngineTest). The Python port in
     * ml_prep/calibrate_threshold.py (`quality_score`) must stay identical.
     */
    internal fun scoreQualityPixels(pixels: IntArray, width: Int, height: Int): Float {
      var brightnessSum = 0.0
      var laplacianSquaredSum = 0.0
      var count = 0
      for (y in 1 until height - 1) {
        val row = y * width
        for (x in 1 until width - 1) {
          val c = luma(pixels[row + x])
          brightnessSum += c
          val laplacian = 4 * c - luma(pixels[row - width + x]) - luma(pixels[row + width + x]) -
            luma(pixels[row + x - 1]) - luma(pixels[row + x + 1])
          laplacianSquaredSum += laplacian * laplacian
          count++
        }
      }
      // Too small to have an interior pixel; fail closed.
      if (count == 0) return 0f

      val meanBrightness = brightnessSum / count
      val exposure = if (meanBrightness < 40 || meanBrightness > 220) {
        0.2f
      } else {
        (1.0 - abs(meanBrightness - 130.0) / 130.0).toFloat()
      }
      val laplacianVariance = laplacianSquaredSum / count
      // Maps variance to 0..1; 500 is where a frame starts to look sharp.
      val sharpness = (laplacianVariance / (laplacianVariance + 500.0)).toFloat()
      return (0.5f * sharpness + 0.5f * exposure).coerceIn(0f, 1f)
    }

    private fun luma(pixel: Int): Double =
      0.299 * ((pixel shr 16) and 0xFF) + 0.587 * ((pixel shr 8) and 0xFF) + 0.114 * (pixel and 0xFF)

    /**
     * Pixel rect of the face box region, expanded by [margin] of the box size
     * on each side and clamped to the frame. Returns
     * `[left, top, right, bottom]`. Pure Kotlin, unit-tested on the JVM.
     * ml_prep/compare_quality.py uses the same margin.
     */
    internal fun faceRegionRect(
      box: FaceBox,
      frameWidth: Int,
      frameHeight: Int,
      margin: Float = FACE_REGION_MARGIN
    ): IntArray {
      val mx = box.nw * margin
      val my = box.nh * margin
      val left = ((box.nx - mx) * frameWidth).toInt().coerceIn(0, frameWidth)
      val top = ((box.ny - my) * frameHeight).toInt().coerceIn(0, frameHeight)
      val right = ((box.nx + box.nw + mx) * frameWidth).toInt().coerceIn(0, frameWidth)
      val bottom = ((box.ny + box.nh + my) * frameHeight).toInt().coerceIn(0, frameHeight)
      return intArrayOf(left, top, right, bottom)
    }
  }
}

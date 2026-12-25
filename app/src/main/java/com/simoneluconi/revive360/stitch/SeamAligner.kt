package com.simoneluconi.revive360.stitch

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Per-band alignment estimate along the dual-fisheye overlap ring.
 *
 * @property bandIndex Zero-based index of the elevation band along the seam.
 * @property shiftPx Estimated horizontal offset in pixels such that
 *   `backStrip[x + shiftPx]` aligns with `frontStrip[x]`.
 * @property confidence Normalized correlation confidence in `0f..1f`.
 */
data class SeamBandShift(
    val bandIndex: Int,
    val shiftPx: Float,
    val confidence: Float,
)

/**
 * CPU-side adaptive seam displacement estimator using zero-mean normalized cross-correlation
 * (ZNCC) with parabolic sub-pixel refinement and confidence-weighted smoothing across bands.
 *
 * Produces a compact 1D lookup table suitable for passing as a uniform array or 1D texture
 * into `SphereShader` to compensate residual parallax along the front/back lens seam.
 */
object SeamAligner {

    private const val MIN_VARIANCE_PER_SAMPLE = 1e-12
    private const val PARABOLA_EPSILON = 1e-12

    /**
     * Estimates the 1D horizontal shift between [frontStrip] and [backStrip] via ZNCC over
     * `[-maxShift..maxShift]`, followed by 3-point parabolic sub-pixel refinement around the peak.
     *
     * Supports both single-row strips (`size == width`) and multi-row strips (`size == rows * width`,
     * row-major). Sign convention: positive `shiftPx` means features at `x` in [frontStrip] appear
     * at `x + shiftPx` in [backStrip], i.e. `backStrip[x + shiftPx] ≈ frontStrip[x]`.
     *
     * @return `(shiftPx, confidence)` with `confidence` clamped to `0f..1f`. Returns `0f to 0f`
     *   for invalid dimensions, non-positive [maxShift], non-finite inputs, or flat/zero-variance strips.
     */
    fun estimateShift(
        frontStrip: FloatArray,
        backStrip: FloatArray,
        width: Int,
        maxShift: Int,
    ): Pair<Float, Float> {
        if (width <= 2 || maxShift <= 0) return 0f to 0f
        if (frontStrip.isEmpty() || frontStrip.size != backStrip.size || frontStrip.size % width != 0) {
            return 0f to 0f
        }
        for (i in frontStrip.indices) {
            if (!frontStrip[i].isFinite() || !backStrip[i].isFinite()) return 0f to 0f
        }

        val rows = frontStrip.size / width
        val effectiveMax = min(maxShift, (width - 3) / 2)
        if (effectiveMax <= 0) return 0f to 0f

        val xStart = effectiveMax
        val xEnd = width - effectiveMax
        val overlap = xEnd - xStart
        val sampleCount = rows * overlap
        if (sampleCount < 2) return 0f to 0f

        var sumF = 0.0
        for (r in 0 until rows) {
            val base = r * width
            for (x in xStart until xEnd) {
                sumF += frontStrip[base + x]
            }
        }
        val meanF = sumF / sampleCount
        var varF = 0.0
        for (r in 0 until rows) {
            val base = r * width
            for (x in xStart until xEnd) {
                val df = frontStrip[base + x] - meanF
                varF += df * df
            }
        }
        val minVar = MIN_VARIANCE_PER_SAMPLE * sampleCount
        if (varF <= minVar) return 0f to 0f

        val count = 2 * effectiveMax + 1
        val scores = DoubleArray(count) { Double.NEGATIVE_INFINITY }

        for (idx in 0 until count) {
            val shift = idx - effectiveMax
            var sumB = 0.0
            for (r in 0 until rows) {
                val base = r * width
                for (x in xStart until xEnd) {
                    sumB += backStrip[base + x + shift]
                }
            }
            val meanB = sumB / sampleCount

            var varB = 0.0
            var cov = 0.0
            for (r in 0 until rows) {
                val base = r * width
                for (x in xStart until xEnd) {
                    val df = frontStrip[base + x] - meanF
                    val db = backStrip[base + x + shift] - meanB
                    varB += db * db
                    cov += df * db
                }
            }
            if (varB > minVar) {
                scores[idx] = cov / sqrt(varF * varB)
            }
        }

        var bestIdx = -1
        var bestScore = Double.NEGATIVE_INFINITY
        for (i in 0 until count) {
            if (scores[i] > bestScore) {
                bestScore = scores[i]
                bestIdx = i
            }
        }
        if (bestIdx < 0 || !bestScore.isFinite() || bestScore <= 0.0) return 0f to 0f

        var delta = 0.0
        if (bestScore < 1.0 - 1e-6 && bestIdx in 1 until (count - 1)) {
            val y0 = scores[bestIdx - 1]
            val y1 = scores[bestIdx]
            val y2 = scores[bestIdx + 1]
            if (y0.isFinite() && y2.isFinite()) {
                val denom = 2.0 * (y0 - 2.0 * y1 + y2)
                if (denom < -PARABOLA_EPSILON) {
                    delta = ((y0 - y2) / denom).coerceIn(-0.5, 0.5)
                }
            }
        }

        val shiftPx = ((bestIdx - effectiveMax) + delta).toFloat().let { if (it == 0f) 0f else it }
        val confidence = bestScore.toFloat().coerceIn(0f, 1f)
        return shiftPx to confidence
    }

    /**
     * Estimates raw per-band shifts and confidences without cross-band smoothing.
     * Each element of [frontBands] and [backBands] is treated as a 1D strip (`width = front.size`).
     */
    fun estimateBandShiftDetails(
        frontBands: List<FloatArray>,
        backBands: List<FloatArray>,
        maxShift: Int,
    ): List<SeamBandShift> {
        val count = min(frontBands.size, backBands.size)
        if (count == 0) return emptyList()
        return List(count) { i ->
            val front = frontBands[i]
            val back = backBands[i]
            val (shift, conf) = if (front.size == back.size && front.isNotEmpty()) {
                estimateShift(front, back, width = front.size, maxShift = maxShift)
            } else {
                0f to 0f
            }
            SeamBandShift(bandIndex = i, shiftPx = shift, confidence = conf)
        }
    }

    /**
     * Estimates per-band seam shifts and applies [smoothPasses] passes of confidence-weighted
     * 1-2-1 smoothing clamped to `[-maxShift, maxShift]` so low-confidence or flat outlier bands
     * conform to consistent neighbors without introducing seam tears.
     */
    fun estimateBandShifts(
        frontBands: List<FloatArray>,
        backBands: List<FloatArray>,
        maxShift: Int,
        smoothPasses: Int = 2,
    ): FloatArray {
        val details = estimateBandShiftDetails(frontBands, backBands, maxShift)
        if (details.isEmpty()) return FloatArray(0)
        val n = details.size
        val limit = max(0f, maxShift.toFloat())
        var shifts = FloatArray(n) { details[it].shiftPx.coerceIn(-limit, limit) }
        var confs = FloatArray(n) { details[it].confidence }
        if (n == 1 || smoothPasses <= 0 || maxShift <= 0) return shifts

        repeat(smoothPasses) {
            val nextShifts = FloatArray(n)
            val nextConfs = FloatArray(n)
            for (i in 0 until n) {
                val wPrev = if (i > 0) confs[i - 1] else 0f
                val wCurr = 2f * confs[i]
                val wNext = if (i + 1 < n) confs[i + 1] else 0f
                val totalW = wPrev + wCurr + wNext
                if (totalW > 1e-6f) {
                    var sum = wCurr * shifts[i]
                    var kernelSum = 2f
                    if (i > 0) {
                        sum += wPrev * shifts[i - 1]
                        kernelSum += 1f
                    }
                    if (i + 1 < n) {
                        sum += wNext * shifts[i + 1]
                        kernelSum += 1f
                    }
                    nextShifts[i] = (sum / totalW).coerceIn(-limit, limit)
                    nextConfs[i] = (totalW / kernelSum).coerceIn(0f, 1f)
                } else {
                    nextShifts[i] = shifts[i]
                    nextConfs[i] = 0f
                }
            }
            shifts = nextShifts
            confs = nextConfs
        }
        return shifts
    }

    /**
     * Linearly interpolates smoothed per-band [shifts] into a uniform 1D lookup table of length
     * [lutSize] ready for upload to `SphereShader`.
     *
     * Returns an empty array if [shifts] is empty or [lutSize] is not positive.
     */
    fun buildLookupTable(shifts: FloatArray, lutSize: Int): FloatArray {
        if (shifts.isEmpty() || lutSize <= 0) return FloatArray(0)
        if (shifts.size == 1 || lutSize == 1) return FloatArray(lutSize) { shifts[0] }

        val out = FloatArray(lutSize)
        val lastShiftIdx = shifts.size - 1
        val lastLutIdx = lutSize - 1
        for (i in 0 until lutSize) {
            out[i] = when (i) {
                0 -> shifts[0]
                lastLutIdx -> shifts[lastShiftIdx]
                else -> {
                    val pos = i.toDouble() * lastShiftIdx / lastLutIdx
                    val lo = pos.toInt().coerceIn(0, lastShiftIdx - 1)
                    val frac = pos - lo
                    (shifts[lo] * (1.0 - frac) + shifts[lo + 1] * frac).toFloat()
                }
            }
        }
        return out
    }
}

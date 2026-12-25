package com.simoneluconi.revive360.stitch

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SeamAlignerTest {

    private fun syntheticSignal(x: Double): Double {
        val pulse = exp(-((x - 32.0) * (x - 32.0)) / (2.0 * 4.0 * 4.0))
        val wave = 0.35 * cos(2.0 * PI * x / 23.0)
        return pulse + wave
    }

    private fun makeStrip(width: Int, shift: Double, rows: Int = 1): FloatArray {
        val out = FloatArray(width * rows)
        for (r in 0 until rows) {
            for (x in 0 until width) {
                out[r * width + x] = syntheticSignal(x.toDouble() - shift).toFloat()
            }
        }
        return out
    }

    @Test
    fun recoversExactPositiveAndNegativeIntegerShifts() {
        val width = 64
        val front = makeStrip(width, shift = 0.0)

        val backPos = makeStrip(width, shift = 4.0)
        val (shiftPos, confPos) = SeamAligner.estimateShift(front, backPos, width, maxShift = 8)
        assertEquals(4.0f, shiftPos, 1e-3f)
        assertTrue("Expected high confidence, got $confPos", confPos > 0.99f)

        val backNeg = makeStrip(width, shift = -3.0)
        val (shiftNeg, confNeg) = SeamAligner.estimateShift(front, backNeg, width, maxShift = 8)
        assertEquals(-3.0f, shiftNeg, 1e-3f)
        assertTrue("Expected high confidence, got $confNeg", confNeg > 0.99f)
    }

    @Test
    fun recoversSubPixelShiftInMultiRowStrip() {
        val width = 64
        val rows = 3
        val front = makeStrip(width, shift = 0.0, rows = rows)

        val backPos = makeStrip(width, shift = 2.3, rows = rows)
        val (shiftPos, confPos) = SeamAligner.estimateShift(front, backPos, width, maxShift = 8)
        assertEquals(2.3f, shiftPos, 0.05f)
        assertTrue("Expected high confidence, got $confPos", confPos > 0.98f)

        val backHalf = makeStrip(width, shift = -1.5, rows = rows)
        val (shiftHalf, confHalf) = SeamAligner.estimateShift(front, backHalf, width, maxShift = 8)
        assertEquals(-1.5f, shiftHalf, 0.05f)
        assertTrue("Expected high confidence, got $confHalf", confHalf > 0.98f)
    }

    @Test
    fun flatAndInvalidInputsReturnZeroWithoutNaN() {
        val flatFront = FloatArray(64) { 0.42f }
        val texturedBack = makeStrip(64, shift = 2.0)

        val (s1, c1) = SeamAligner.estimateShift(flatFront, texturedBack, width = 64, maxShift = 6)
        assertEquals(0f, s1, 0f)
        assertEquals(0f, c1, 0f)
        assertFalse(s1.isNaN() || c1.isNaN())

        val (s2, c2) = SeamAligner.estimateShift(flatFront, flatFront.copyOf(), width = 64, maxShift = 6)
        assertEquals(0f, s2, 0f)
        assertEquals(0f, c2, 0f)

        val (s3, c3) = SeamAligner.estimateShift(FloatArray(0), FloatArray(0), width = 64, maxShift = 6)
        assertEquals(0f, s3, 0f)
        assertEquals(0f, c3, 0f)

        val (s4, c4) = SeamAligner.estimateShift(texturedBack, texturedBack, width = 64, maxShift = 0)
        assertEquals(0f, s4, 0f)
        assertEquals(0f, c4, 0f)

        val (s5, c5) = SeamAligner.estimateShift(texturedBack, FloatArray(63), width = 64, maxShift = 4)
        assertEquals(0f, s5, 0f)
        assertEquals(0f, c5, 0f)
    }

    @Test
    fun smoothingDampsLowConfidenceOutlierBand() {
        val width = 64
        val trueShift = 3.0
        val frontBands = List(5) { idx ->
            if (idx == 2) FloatArray(width) { 0.5f } else makeStrip(width, shift = 0.0)
        }
        val backBands = List(5) { idx ->
            if (idx == 2) makeStrip(width, shift = -6.0) else makeStrip(width, shift = trueShift)
        }

        val details = SeamAligner.estimateBandShiftDetails(frontBands, backBands, maxShift = 8)
        assertEquals(5, details.size)
        assertEquals(0f, details[2].confidence, 0f)

        val smoothed = SeamAligner.estimateBandShifts(frontBands, backBands, maxShift = 8, smoothPasses = 2)
        assertEquals(5, smoothed.size)
        for (i in smoothed.indices) {
            assertEquals("Band $i should follow consistent neighbors", 3.0f, smoothed[i], 0.05f)
        }
    }

    @Test
    fun buildLookupTableInterpolatesEndpointsMidpointAndEdgeCases() {
        val lut = SeamAligner.buildLookupTable(floatArrayOf(0f, 10f), lutSize = 5)
        assertArrayEquals(floatArrayOf(0f, 2.5f, 5f, 7.5f, 10f), lut, 1e-5f)

        val multi = SeamAligner.buildLookupTable(floatArrayOf(-2f, 4f, 6f), lutSize = 5)
        assertEquals(-2f, multi[0], 1e-6f)
        assertEquals(1f, multi[1], 1e-6f)
        assertEquals(4f, multi[2], 1e-6f)
        assertEquals(5f, multi[3], 1e-6f)
        assertEquals(6f, multi[4], 1e-6f)

        val single = SeamAligner.buildLookupTable(floatArrayOf(3.5f), lutSize = 4)
        assertArrayEquals(floatArrayOf(3.5f, 3.5f, 3.5f, 3.5f), single, 1e-6f)

        assertEquals(0, SeamAligner.buildLookupTable(floatArrayOf(), lutSize = 8).size)
        assertEquals(0, SeamAligner.buildLookupTable(floatArrayOf(1f, 2f), lutSize = 0).size)
    }
}

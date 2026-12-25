package com.simoneluconi.revive360.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SpatialMediaInspectorTest {

    @Test
    fun detectsV1UuidAndStitchedEquirectangularXml() {
        val xml = """<?xml version="1.0"?>
<rdf:SphericalVideo xmlns:rdf="http://www.w3.org/1999/02/22-rdf-syntax-ns#" xmlns:GSpherical="http://ns.google.com/videos/1.0/spherical/">
<GSpherical:Spherical>true</GSpherical:Spherical>
<GSpherical:Stitched>true</GSpherical:Stitched>
<GSpherical:ProjectionType>equirectangular</GSpherical:ProjectionType>
</rdf:SphericalVideo>"""
        val uuidBox = box(
            "uuid",
            SpatialMediaInspector.V1_UUID_BYTES + xml.toByteArray(Charsets.UTF_8),
        )
        val mp4 = box("ftyp", ByteArray(8)) + box("moov", box("trak", uuidBox))

        val report = SpatialMediaInspector.inspect(mp4)
        assertTrue(report.hasV1Uuid)
        assertNotNull(report.v1Xml)
        assertTrue(report.v1Xml!!.contains("GSpherical:Spherical"))
        assertTrue(report.v1StitchedEquirect)
        assertFalse(report.hasV2Sv3d)
        assertFalse(report.hasV2Equi)
        assertFalse(report.hasV2St3d)
    }

    @Test
    fun detectsV2BoxesFromBuildV2BoxesRoundTrip() {
        val v2Boxes = SpatialMediaInspector.buildV2Boxes("Gear360Alive")
        val avc1 = box("avc1", ByteArray(78) + v2Boxes)
        val stsdPayload = ByteBuffer.allocate(8 + avc1.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(0) // version + flags
            .putInt(1) // entry_count = 1
            .put(avc1)
            .array()
        val stsd = box("stsd", stsdPayload)
        val mp4 = box(
            "moov",
            box(
                "trak",
                box("mdia", box("minf", box("stbl", stsd))),
            ),
        )

        val report = SpatialMediaInspector.inspect(mp4)
        assertFalse(report.hasV1Uuid)
        assertNull(report.v1Xml)
        assertFalse(report.v1StitchedEquirect)
        assertTrue(report.hasV2St3d)
        assertTrue(report.hasV2Sv3d)
        assertTrue(report.hasV2Equi)
    }

    @Test
    fun listsUdtaAtomsAndInspectsAcgyPayload() {
        val acgyPayload = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN)
            .putInt(1001)
            .putInt(-42)
            .putInt(0x12345678)
            .putInt(7)
            .putInt(999)
            .array()
        val udta = box(
            "udta",
            box("opax", ByteArray(16)) +
                box("opai", ByteArray(12)) +
                box("vrot", ByteArray(8)) +
                box("acgy", acgyPayload),
        )
        val mp4 = box("moov", udta)

        val report = SpatialMediaInspector.inspect(mp4)
        assertEquals(listOf("opax", "opai", "vrot", "acgy"), report.udtaAtoms)

        val acgy = SpatialMediaInspector.inspectAcgy(mp4)
        assertNotNull(acgy)
        assertEquals(20, acgy!!.payloadBytes)
        assertEquals(listOf(1001, -42, 0x12345678, 7, 999), acgy.leadingInts)

        val withoutAcgy = box("moov", box("udta", box("opax", ByteArray(8))))
        assertNull(SpatialMediaInspector.inspectAcgy(withoutAcgy))
    }

    @Test
    fun handlesEmptyTruncatedZeroExtendedAndCorruptBoxSizesSafely() {
        val emptyReport = SpatialMediaInspector.inspect(ByteArray(0))
        assertFalse(emptyReport.hasV1Uuid)
        assertTrue(emptyReport.udtaAtoms.isEmpty())
        assertNull(SpatialMediaInspector.inspectAcgy(ByteArray(0)))

        // Truncated header (5 bytes)
        val truncated = byteArrayOf(0, 0, 0, 20, 'm'.code.toByte())
        assertFalse(SpatialMediaInspector.inspect(truncated).hasV1Uuid)
        assertNull(SpatialMediaInspector.inspectAcgy(truncated))

        // size == 0 (extends to container end) for moov and udta
        val zeroSizeUdta = boxZeroSize("udta", box("vrot", ByteArray(8)))
        val zeroSizeMoov = boxZeroSize("moov", zeroSizeUdta)
        val zeroReport = SpatialMediaInspector.inspect(zeroSizeMoov)
        assertEquals(listOf("vrot"), zeroReport.udtaAtoms)

        // size == 1 (64-bit extended size) for moov
        val extMoov = box64("moov", box("udta", box("opax", ByteArray(4))))
        val extReport = SpatialMediaInspector.inspect(extMoov)
        assertEquals(listOf("opax"), extReport.udtaAtoms)

        // Corrupt / huge size that would overflow 64-bit signed arithmetic if unchecked
        val corruptHuge = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
            .putInt(1)
            .put("moov".toByteArray(Charsets.US_ASCII))
            .putLong(Long.MAX_VALUE)
            .putInt(0)
            .putInt(0)
            .array()
        val corruptReport = SpatialMediaInspector.inspect(corruptHuge)
        assertFalse(corruptReport.hasV1Uuid)
        assertTrue(corruptReport.udtaAtoms.isEmpty())
        assertNull(SpatialMediaInspector.inspectAcgy(corruptHuge))

        // Corrupt tiny size (< 8)
        val corruptTiny = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
            .putInt(4)
            .put("moov".toByteArray(Charsets.US_ASCII))
            .putLong(0L)
            .array()
        assertTrue(SpatialMediaInspector.inspect(corruptTiny).udtaAtoms.isEmpty())
    }

    @Test
    fun inspectsFileSafelyViaRandomAccessFile() {
        val v2Boxes = SpatialMediaInspector.buildV2Boxes("Gear360Alive")
        val avc1 = box("avc1", ByteArray(78) + v2Boxes)
        val stsdPayload = ByteBuffer.allocate(8 + avc1.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(0)
            .putInt(1)
            .put(avc1)
            .array()
        val mp4 = box("ftyp", ByteArray(12)) +
            box("mdat", ByteArray(1024)) +
            box(
                "moov",
                box("udta", box("opax", ByteArray(8)) + box("vrot", ByteArray(8))) +
                    box("trak", box("mdia", box("minf", box("stbl", box("stsd", stsdPayload))))),
            )

        val tmp = File.createTempFile("spatial_inspector_test_", ".mp4")
        try {
            tmp.writeBytes(mp4)
            val report = SpatialMediaInspector.inspect(tmp)
            assertTrue(report.hasV2St3d)
            assertTrue(report.hasV2Sv3d)
            assertTrue(report.hasV2Equi)
            assertEquals(listOf("opax", "vrot"), report.udtaAtoms)
        } finally {
            tmp.delete()
        }
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val total = 8 + payload.size
        return ByteBuffer.allocate(total).order(ByteOrder.BIG_ENDIAN)
            .putInt(total)
            .put(type.toByteArray(Charsets.US_ASCII))
            .put(payload)
            .array()
    }

    private fun boxZeroSize(type: String, payload: ByteArray): ByteArray {
        return ByteBuffer.allocate(8 + payload.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(0)
            .put(type.toByteArray(Charsets.US_ASCII))
            .put(payload)
            .array()
    }

    private fun box64(type: String, payload: ByteArray): ByteArray {
        val total = 16L + payload.size
        return ByteBuffer.allocate(16 + payload.size).order(ByteOrder.BIG_ENDIAN)
            .putInt(1)
            .put(type.toByteArray(Charsets.US_ASCII))
            .putLong(total)
            .put(payload)
            .array()
    }

    private operator fun ByteArray.plus(other: ByteArray): ByteArray =
        ByteArrayOutputStream(size + other.size).apply {
            write(this@plus)
            write(other)
        }.toByteArray()
}

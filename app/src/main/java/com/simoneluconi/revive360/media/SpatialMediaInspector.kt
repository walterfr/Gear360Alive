package com.simoneluconi.revive360.media

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Summary of Spatial Media V1/V2 metadata and `moov/udta` atoms found in an MP4 container.
 */
data class SpatialReport(
    val hasV1Uuid: Boolean,
    val v1Xml: String?,
    val v1StitchedEquirect: Boolean,
    val hasV2Sv3d: Boolean,
    val hasV2Equi: Boolean,
    val hasV2St3d: Boolean,
    val udtaAtoms: List<String>,
)

/**
 * Raw payload summary for Gear 360's `moov/udta/acgy` atom without assuming unverified field meanings.
 */
data class AcgySummary(
    val payloadBytes: Int,
    val leadingInts: List<Int>,
)

/**
 * Pure-Kotlin MP4 box inspector and Spatial Media V2 (`st3d`, `sv3d`) builder.
 */
object SpatialMediaInspector {
    private const val MAX_XML_BYTES = 1024 * 1024
    private const val VISUAL_SAMPLE_ENTRY_FIXED_BYTES = 78L
    private const val MAX_LEADING_ACGY_INTS = 8

    private val VISUAL_SAMPLE_ENTRIES = setOf(
        "avc1", "avc2", "avc3", "avc4",
        "hvc1", "hev1", "mp4v",
        "vp08", "vp09", "av01",
        "dvh1", "dvhe", "encv",
    )

    /** V1 UUID specified by Frente 3 (`FFCC8263-F855-4A93-8814-587A02521FBD`). */
    val V1_UUID_BYTES: ByteArray = byteArrayOf(
        0xff.toByte(), 0xcc.toByte(), 0x82.toByte(), 0x63.toByte(),
        0xf8.toByte(), 0x55.toByte(), 0x4a.toByte(), 0x93.toByte(),
        0x88.toByte(), 0x14.toByte(), 0x58.toByte(), 0x7a.toByte(),
        0x02.toByte(), 0x52.toByte(), 0x1f.toByte(), 0xbd.toByte(),
    )

    /** Official `google/spatial-media` V1 RFC UUID (`ffcc8263-f855-4a93-8814-587a02521fdd`). */
    val V1_RFC_UUID_BYTES: ByteArray = byteArrayOf(
        0xff.toByte(), 0xcc.toByte(), 0x82.toByte(), 0x63.toByte(),
        0xf8.toByte(), 0x55.toByte(), 0x4a.toByte(), 0x93.toByte(),
        0x88.toByte(), 0x14.toByte(), 0x58.toByte(), 0x7a.toByte(),
        0x02.toByte(), 0x52.toByte(), 0x1f.toByte(), 0xdd.toByte(),
    )

    /**
     * Inspects an MP4 byte array for Spatial Media V1/V2 boxes and `moov/udta` atoms.
     */
    fun inspect(mp4Bytes: ByteArray): SpatialReport = inspectSource(ByteArraySource(mp4Bytes))

    /**
     * Inspects an MP4 [file] via [RandomAccessFile], skipping `mdat` without loading large files into RAM.
     */
    fun inspect(file: File): SpatialReport {
        if (!file.isFile) return emptyReport()
        return runCatching {
            RandomAccessFile(file, "r").use { raf ->
                inspectSource(RafSource(raf, raf.length()))
            }
        }.getOrDefault(emptyReport())
    }

    /**
     * Builds Spatial Media V2 boxes (`st3d` + `sv3d` -> `svhd`, `proj` -> `prhd`, `equi`)
     * ready to be placed inside a `VisualSampleEntry` (`avc1`/`hvc1`/`hev1`).
     */
    fun buildV2Boxes(sourceName: String = "Gear360Alive"): ByteArray {
        val st3d = ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN)
            .putInt(13)
            .putAscii("st3d")
            .putInt(0) // version(1B=0) + flags(3B=0)
            .put(0.toByte()) // stereo_mode = 0 (mono)
            .array()

        val nameBytes = sourceName.toByteArray(Charsets.UTF_8)
        val svhdSize = 12 + nameBytes.size + 1
        val svhd = ByteBuffer.allocate(svhdSize).order(ByteOrder.BIG_ENDIAN)
            .putInt(svhdSize)
            .putAscii("svhd")
            .putInt(0) // version(1B=0) + flags(3B=0)
            .put(nameBytes)
            .put(0.toByte())
            .array()

        val prhd = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN)
            .putInt(24)
            .putAscii("prhd")
            .putInt(0) // version(1B=0) + flags(3B=0)
            .putInt(0) // pose_yaw_degrees
            .putInt(0) // pose_pitch_degrees
            .putInt(0) // pose_roll_degrees
            .array()

        val equi = ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN)
            .putInt(28)
            .putAscii("equi")
            .putInt(0) // version(1B=0) + flags(3B=0)
            .putInt(0) // projection_bounds_top
            .putInt(0) // projection_bounds_bottom
            .putInt(0) // projection_bounds_left
            .putInt(0) // projection_bounds_right
            .array()

        val projSize = 8 + prhd.size + equi.size
        val proj = ByteBuffer.allocate(projSize).order(ByteOrder.BIG_ENDIAN)
            .putInt(projSize)
            .putAscii("proj")
            .put(prhd)
            .put(equi)
            .array()

        val sv3dSize = 8 + svhd.size + proj.size
        val sv3d = ByteBuffer.allocate(sv3dSize).order(ByteOrder.BIG_ENDIAN)
            .putInt(sv3dSize)
            .putAscii("sv3d")
            .put(svhd)
            .put(proj)
            .array()

        return ByteArrayOutputStream(st3d.size + sv3d.size).apply {
            write(st3d)
            write(sv3d)
        }.toByteArray()
    }

    /**
     * Safely locates `moov/udta/acgy` and summarizes its payload length and up to 8 leading big-endian `Int`s.
     */
    fun inspectAcgy(mp4Bytes: ByteArray): AcgySummary? {
        val src = ByteArraySource(mp4Bytes)
        var result: AcgySummary? = null
        forEachBox(src, 0L, src.length) { moov ->
            if (moov.type != "moov") return@forEachBox true
            forEachBox(src, moov.payloadStart, moov.end) { moovChild ->
                if (moovChild.type != "udta") return@forEachBox true
                forEachBox(src, moovChild.payloadStart, moovChild.end) { udtaChild ->
                    if (udtaChild.type != "acgy") return@forEachBox true
                    val payloadSizeLong = udtaChild.end - udtaChild.payloadStart
                    val payloadBytes = payloadSizeLong.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                    val wordCount = minOf(MAX_LEADING_ACGY_INTS, payloadBytes / 4)
                    val ints = ArrayList<Int>(wordCount)
                    for (i in 0 until wordCount) {
                        val word = src.readUInt32(udtaChild.payloadStart + i * 4L)?.toInt() ?: break
                        ints += word
                    }
                    result = AcgySummary(payloadBytes = payloadBytes, leadingInts = ints)
                    false
                }
                result == null
            }
            result == null
        }
        return result
    }

    private fun inspectSource(src: ByteSource): SpatialReport {
        var hasV1Uuid = false
        var v1Xml: String? = null
        var v1StitchedEquirect = false
        var hasV2Sv3d = false
        var hasV2Equi = false
        var hasV2St3d = false
        val udtaAtoms = mutableListOf<String>()

        forEachBox(src, 0L, src.length) { top ->
            if (top.type != "moov") return@forEachBox true
            forEachBox(src, top.payloadStart, top.end) { moovChild ->
                when (moovChild.type) {
                    "udta" -> {
                        forEachBox(src, moovChild.payloadStart, moovChild.end) { atom ->
                            udtaAtoms += atom.type
                            true
                        }
                    }
                    "trak" -> {
                        forEachBox(src, moovChild.payloadStart, moovChild.end) { trakChild ->
                            when (trakChild.type) {
                                "uuid" -> {
                                    val payloadSize = trakChild.end - trakChild.payloadStart
                                    if (payloadSize >= 16L) {
                                        val uuidBytes = src.readBytes(trakChild.payloadStart, 16)
                                        if (uuidBytes != null && matchesV1Uuid(uuidBytes)) {
                                            hasV1Uuid = true
                                            val xmlLen = minOf(payloadSize - 16L, MAX_XML_BYTES.toLong()).toInt()
                                            val xmlBytes = src.readBytes(trakChild.payloadStart + 16L, xmlLen)
                                            if (xmlBytes != null) {
                                                val xml = String(xmlBytes, Charsets.UTF_8)
                                                if (v1Xml == null) v1Xml = xml
                                                if (xml.contains("stitched>true", ignoreCase = true) &&
                                                    xml.contains("equirectangular", ignoreCase = true)
                                                ) {
                                                    v1StitchedEquirect = true
                                                }
                                            }
                                        }
                                    }
                                }
                                "mdia" -> {
                                    scanMdiaForV2(src, trakChild.payloadStart, trakChild.end) { st3d, sv3d, equi ->
                                        if (st3d) hasV2St3d = true
                                        if (sv3d) hasV2Sv3d = true
                                        if (equi) hasV2Equi = true
                                    }
                                }
                            }
                            true
                        }
                    }
                }
                true
            }
            true
        }

        return SpatialReport(
            hasV1Uuid = hasV1Uuid,
            v1Xml = v1Xml,
            v1StitchedEquirect = v1StitchedEquirect,
            hasV2Sv3d = hasV2Sv3d,
            hasV2Equi = hasV2Equi,
            hasV2St3d = hasV2St3d,
            udtaAtoms = udtaAtoms,
        )
    }

    private fun scanMdiaForV2(
        src: ByteSource,
        mdiaStart: Long,
        mdiaEnd: Long,
        onFound: (st3d: Boolean, sv3d: Boolean, equi: Boolean) -> Unit,
    ) {
        forEachBox(src, mdiaStart, mdiaEnd) { mdiaChild ->
            if (mdiaChild.type != "minf") return@forEachBox true
            forEachBox(src, mdiaChild.payloadStart, mdiaChild.end) { minfChild ->
                if (minfChild.type != "stbl") return@forEachBox true
                forEachBox(src, minfChild.payloadStart, minfChild.end) { stblChild ->
                    if (stblChild.type != "stsd") return@forEachBox true
                    scanStsdForV2(src, stblChild.payloadStart, stblChild.end, onFound)
                    true
                }
                true
            }
            true
        }
    }

    private fun scanStsdForV2(
        src: ByteSource,
        stsdPayloadStart: Long,
        stsdEnd: Long,
        onFound: (st3d: Boolean, sv3d: Boolean, equi: Boolean) -> Unit,
    ) {
        // stsd FullBox header: version+flags (4B) + entry_count (4B)
        if (stsdEnd - stsdPayloadStart < 8L) return
        val entryCount = src.readUInt32(stsdPayloadStart + 4L) ?: return
        var seen = 0L
        forEachBox(src, stsdPayloadStart + 8L, stsdEnd) { entry ->
            if (seen >= entryCount) return@forEachBox false
            seen++
            val entryPayloadSize = entry.end - entry.payloadStart
            if (entry.type in VISUAL_SAMPLE_ENTRIES && entryPayloadSize >= VISUAL_SAMPLE_ENTRY_FIXED_BYTES) {
                val childStart = entry.payloadStart + VISUAL_SAMPLE_ENTRY_FIXED_BYTES
                forEachBox(src, childStart, entry.end) { child ->
                    when (child.type) {
                        "st3d" -> onFound(true, false, false)
                        "sv3d" -> {
                            onFound(false, true, false)
                            scanSv3dForEqui(src, child.payloadStart, child.end) {
                                onFound(false, false, true)
                            }
                        }
                    }
                    true
                }
            }
            true
        }
    }

    private fun scanSv3dForEqui(
        src: ByteSource,
        sv3dStart: Long,
        sv3dEnd: Long,
        onEqui: () -> Unit,
    ) {
        forEachBox(src, sv3dStart, sv3dEnd) { sv3dChild ->
            if (sv3dChild.type != "proj") return@forEachBox true
            forEachBox(src, sv3dChild.payloadStart, sv3dChild.end) { projChild ->
                if (projChild.type == "equi") onEqui()
                true
            }
            true
        }
    }

    private fun matchesV1Uuid(uuidBytes: ByteArray): Boolean =
        uuidBytes.contentEquals(V1_UUID_BYTES) || uuidBytes.contentEquals(V1_RFC_UUID_BYTES)

    private fun emptyReport() = SpatialReport(
        hasV1Uuid = false,
        v1Xml = null,
        v1StitchedEquirect = false,
        hasV2Sv3d = false,
        hasV2Equi = false,
        hasV2St3d = false,
        udtaAtoms = emptyList(),
    )

    private data class BoxBounds(
        val type: String,
        val payloadStart: Long,
        val end: Long,
    )

    private inline fun forEachBox(
        src: ByteSource,
        start: Long,
        end: Long,
        visitor: (BoxBounds) -> Boolean,
    ) {
        var pos = start
        while (pos >= 0L && end - pos >= 8L) {
            val size32 = src.readUInt32(pos) ?: return
            val type = src.readFourCC(pos + 4L) ?: return
            var headerSize = 8L
            val boxSize = when (size32) {
                1L -> {
                    if (end - pos < 16L) return
                    headerSize = 16L
                    src.readInt64(pos + 8L) ?: return
                }
                0L -> end - pos
                else -> size32
            }
            if (boxSize < headerSize || boxSize > end - pos) return
            val boxEnd = pos + boxSize
            val shouldContinue = visitor(BoxBounds(type, pos + headerSize, boxEnd))
            if (!shouldContinue) return
            pos = boxEnd
        }
    }

    private fun ByteBuffer.putAscii(fourCC: String): ByteBuffer =
        put(fourCC.toByteArray(Charsets.US_ASCII))

    private interface ByteSource {
        val length: Long
        fun readUInt32(pos: Long): Long?
        fun readInt64(pos: Long): Long?
        fun readFourCC(pos: Long): String?
        fun readBytes(pos: Long, count: Int): ByteArray?
    }

    private class ByteArraySource(private val data: ByteArray) : ByteSource {
        override val length: Long = data.size.toLong()

        override fun readUInt32(pos: Long): Long? {
            if (pos < 0L || length - pos < 4L) return null
            val i = pos.toInt()
            return ((data[i].toLong() and 0xFFL) shl 24) or
                ((data[i + 1].toLong() and 0xFFL) shl 16) or
                ((data[i + 2].toLong() and 0xFFL) shl 8) or
                (data[i + 3].toLong() and 0xFFL)
        }

        override fun readInt64(pos: Long): Long? {
            if (pos < 0L || length - pos < 8L) return null
            val i = pos.toInt()
            return ((data[i].toLong() and 0xFFL) shl 56) or
                ((data[i + 1].toLong() and 0xFFL) shl 48) or
                ((data[i + 2].toLong() and 0xFFL) shl 40) or
                ((data[i + 3].toLong() and 0xFFL) shl 32) or
                ((data[i + 4].toLong() and 0xFFL) shl 24) or
                ((data[i + 5].toLong() and 0xFFL) shl 16) or
                ((data[i + 6].toLong() and 0xFFL) shl 8) or
                (data[i + 7].toLong() and 0xFFL)
        }

        override fun readFourCC(pos: Long): String? {
            if (pos < 0L || length - pos < 4L) return null
            return String(data, pos.toInt(), 4, Charsets.ISO_8859_1)
        }

        override fun readBytes(pos: Long, count: Int): ByteArray? {
            if (count < 0 || pos < 0L || length - pos < count.toLong()) return null
            return data.copyOfRange(pos.toInt(), pos.toInt() + count)
        }
    }

    private class RafSource(
        private val raf: RandomAccessFile,
        override val length: Long,
    ) : ByteSource {
        private val buf4 = ByteArray(4)
        private val buf8 = ByteArray(8)

        override fun readUInt32(pos: Long): Long? {
            if (pos < 0L || length - pos < 4L) return null
            raf.seek(pos)
            raf.readFully(buf4)
            return ((buf4[0].toLong() and 0xFFL) shl 24) or
                ((buf4[1].toLong() and 0xFFL) shl 16) or
                ((buf4[2].toLong() and 0xFFL) shl 8) or
                (buf4[3].toLong() and 0xFFL)
        }

        override fun readInt64(pos: Long): Long? {
            if (pos < 0L || length - pos < 8L) return null
            raf.seek(pos)
            raf.readFully(buf8)
            return ((buf8[0].toLong() and 0xFFL) shl 56) or
                ((buf8[1].toLong() and 0xFFL) shl 48) or
                ((buf8[2].toLong() and 0xFFL) shl 40) or
                ((buf8[3].toLong() and 0xFFL) shl 32) or
                ((buf8[4].toLong() and 0xFFL) shl 24) or
                ((buf8[5].toLong() and 0xFFL) shl 16) or
                ((buf8[6].toLong() and 0xFFL) shl 8) or
                (buf8[7].toLong() and 0xFFL)
        }

        override fun readFourCC(pos: Long): String? {
            if (pos < 0L || length - pos < 4L) return null
            raf.seek(pos)
            raf.readFully(buf4)
            return String(buf4, Charsets.ISO_8859_1)
        }

        override fun readBytes(pos: Long, count: Int): ByteArray? {
            if (count < 0 || pos < 0L || length - pos < count.toLong()) return null
            val out = ByteArray(count)
            raf.seek(pos)
            raf.readFully(out)
            return out
        }
    }
}

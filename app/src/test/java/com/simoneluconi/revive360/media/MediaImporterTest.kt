package com.simoneluconi.revive360.media

import android.content.ContextWrapper
import com.simoneluconi.revive360.protocol.FileKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class MediaImporterTest {
    @Test
    fun onlyCameraPhotosAndVideosAreImported() {
        assertEquals(FileKind.PHOTO, MediaImporter.kindOf("360_0001.JPG"))
        assertEquals(FileKind.VIDEO, MediaImporter.kindOf("360_0002.MP4"))
        assertNull(MediaImporter.kindOf("360_0003.raw"))
        assertNull(MediaImporter.kindOf("info.tg"))
        assertNull(MediaImporter.kindOf("noextension"))
    }

    @Test
    fun aDuplicateNeedsTheSameNameAndSize() {
        val existing = listOf("360_0001.JPG" to 100L)
        assertTrue(MediaImporter.isDuplicate("360_0001.JPG", 100L, existing))
        assertFalse(MediaImporter.isDuplicate("360_0001.JPG", 101L, existing))
        assertFalse(MediaImporter.isDuplicate("360_0002.JPG", 100L, existing))
    }

    @Test
    fun importThrowsCancellationExceptionWhenCancelled() = runTest {
        var thrown: Throwable? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                cancel()
                MediaImporter.import(object : ContextWrapper(null) {}, emptyList()) {}
            } catch (e: CancellationException) {
                thrown = e
                throw e
            }
        }
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(thrown is CancellationException)
    }

    @Test
    fun importItemsStopsAndThrowsOnCancelMidBatch() = runTest {
        val existing = mutableListOf<Pair<String, Long>>()
        val copied = mutableListOf<String>()
        val progressCalls = mutableListOf<Int>()
        var thrown: Throwable? = null
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                MediaImporter.importItems(
                    items = listOf("360_0001.JPG", "360_0002.JPG", "360_0003.JPG"),
                    existing = existing,
                    progress = { progressCalls += it },
                    describeItem = { name -> MediaImporter.Source(name, 10L, 1L) },
                    copyItem = { name, _, _ ->
                        copied += name
                        if (name == "360_0001.JPG") cancel()
                        true
                    },
                )
            } catch (e: CancellationException) {
                thrown = e
                throw e
            }
        }
        job.join()
        assertTrue(thrown is CancellationException)
        assertEquals(listOf("360_0001.JPG"), copied)
        assertEquals(listOf(1), progressCalls)
    }

    @Test
    fun copyStreamStopsBetweenChunksWhenCancelled() {
        val data = ByteArray(150 * 1024) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        var checks = 0
        var thrown: CancellationException? = null
        try {
            MediaImporter.copyStream(ByteArrayInputStream(data), out) {
                checks++
                if (checks == 3) throw CancellationException("cancelled")
            }
        } catch (e: CancellationException) {
            thrown = e
        }
        assertTrue(thrown != null)
        assertEquals(64 * 1024, out.size())
    }

    @Test
    fun copyStreamCopiesMultiChunkStreamCompletely() {
        val data = ByteArray(150 * 1024) { (it % 251).toByte() }
        val out = ByteArrayOutputStream()
        val written = MediaImporter.copyStream(ByteArrayInputStream(data), out) {}
        assertEquals(data.size.toLong(), written)
        assertArrayEquals(data, out.toByteArray())
    }

    @Test
    fun importStateIncludesCancelled() {
        val states: List<ImportState> = listOf(
            ImportState.Idle,
            ImportState.Running(1, 2),
            ImportState.Done(MediaImporter.Result(1, 0, 0, 0)),
            ImportState.Cancelled,
            ImportState.Failed,
        )
        assertTrue(ImportState.Cancelled in states)
    }
}

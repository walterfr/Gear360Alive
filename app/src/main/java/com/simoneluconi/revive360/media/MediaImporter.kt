package com.simoneluconi.revive360.media

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.simoneluconi.revive360.EventLog
import com.simoneluconi.revive360.protocol.FileKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.InputStream
import java.io.OutputStream

/**
 * Copies files the user picked (a card reader, a folder) into the app's folders. The source is only
 * read. A copy that fails, or comes out at another size, is removed and counted as failed.
 */
object MediaImporter {
    data class Result(val imported: Int, val alreadyHere: Int, val skipped: Int, val failed: Int)

    fun kindOf(name: String): FileKind? = when (name.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> FileKind.PHOTO
        "mp4" -> FileKind.VIDEO
        else -> null
    }

    private fun mimeOf(kind: FileKind) = if (kind == FileKind.VIDEO) "video/mp4" else "image/jpeg"

    /** Same name and size: the file the camera numbered is already here. */
    fun isDuplicate(name: String, size: Long, existing: List<Pair<String, Long>>): Boolean = name to size in existing

    /** Every photo and video under a folder the user picked, its subfolders included, sorted by name. */
    fun filesIn(context: Context, tree: Uri, shouldContinue: () -> Boolean = { true }): List<Uri> {
        val found = ArrayList<Pair<String, Uri>>()

        fun walk(documentId: String) {
            if (!shouldContinue()) throw CancellationException("Import cancelled")
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, documentId)
            val columns = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
            )
            context.contentResolver.query(children, columns, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    if (!shouldContinue()) throw CancellationException("Import cancelled")
                    val id = c.getString(0)
                    val name = c.getString(1) ?: continue
                    when {
                        c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR -> walk(id)
                        kindOf(name) != null -> found += name to DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    }
                }
            }
        }
        walk(DocumentsContract.getTreeDocumentId(tree))
        return found.sortedBy { it.first }.map { it.second }
    }

    suspend fun import(context: Context, uris: List<Uri>, progress: (Int) -> Unit): Result {
        currentCoroutineContext().ensureActive()
        val existing = PhoneMedia.list(context).map { it.name to it.size }.toMutableList()
        return importItems(
            items = uris,
            existing = existing,
            progress = progress,
            describeItem = { describe(context, it) },
            copyItem = { uri, source, kind -> copy(context, uri, source, kind) },
        )
    }

    internal suspend fun <T> importItems(
        items: List<T>,
        existing: MutableList<Pair<String, Long>>,
        progress: (Int) -> Unit,
        describeItem: (T) -> Source?,
        copyItem: suspend (T, Source, FileKind) -> Boolean,
    ): Result {
        var imported = 0
        var alreadyHere = 0
        var skipped = 0
        var failed = 0
        items.forEachIndexed { index, item ->
            currentCoroutineContext().ensureActive()
            progress(index + 1)
            val source = describeItem(item)
            val kind = source?.let { kindOf(it.name) }
            when {
                source == null || kind == null -> skipped++
                isDuplicate(source.name, source.size, existing) -> alreadyHere++
                copyItem(item, source, kind) -> {
                    imported++
                    existing += source.name to source.size
                }
                else -> failed++
            }
        }
        EventLog.log("Import: imported $imported, already here $alreadyHere, skipped $skipped, failed $failed")
        return Result(imported, alreadyHere, skipped, failed)
    }

    internal class Source(val name: String, val size: Long, val modifiedSeconds: Long)

    /** The size comes from the open file: a provider's size column can be out of date, even 0. */
    private fun describe(context: Context, uri: Uri): Source? = try {
        val size = context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (!c.moveToFirst()) return@use null
            val modified = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            Source(
                name = c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)),
                size = size,
                modifiedSeconds = if (modified >= 0) c.getLong(modified) / 1000 else 0L,
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        EventLog.log("Import: can't read $uri: ${e.message}")
        null
    }

    private suspend fun copy(context: Context, uri: Uri, source: Source, kind: FileKind): Boolean {
        val coroutineCtx = currentCoroutineContext()
        coroutineCtx.ensureActive()
        return try {
            MediaSaver.publish(context, source.name, kind, mimeOf(kind), source.modifiedSeconds) { out ->
                val input = context.contentResolver.openInputStream(uri) ?: error("can't read ${source.name}")
                val written = input.use { copyStream(it, out) { coroutineCtx.ensureActive() } }
                // statSize is -1 for a file with no known size: then only a read error can tell
                check(source.size < 0 || written == source.size) { "copied $written of ${source.size} bytes" }
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            EventLog.log("Import: ${source.name} failed: ${e.message}")
            false
        }
    }

    internal fun copyStream(input: InputStream, output: OutputStream, ensureActive: () -> Unit): Long {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            ensureActive()
            val read = input.read(buffer)
            if (read < 0) break
            ensureActive()
            output.write(buffer, 0, read)
            total += read
        }
        return total
    }
}

package com.troysfilerenamer.app

import android.content.ContentResolver
import android.net.Uri
import java.io.FileNotFoundException
import android.provider.DocumentsContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import java.util.concurrent.atomic.AtomicLong

/**
 * File access through Android's Storage Access Framework. The user picks a folder with the
 * system folder picker and Android grants this app access to that folder only, so no storage
 * permissions are needed. USB drives and SD cards work the same way.
 */
class SafFiles(private val resolver: ContentResolver) {

    private val nextId = AtomicLong(1)

    private class Entry(val docId: String, val name: String)

    fun displayName(docUri: Uri): String? = try {
        resolver.query(
            docUri,
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
            null, null, null
        )?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    } catch (e: Exception) {
        null
    }

    fun rootName(tree: Uri): String {
        val docId = DocumentsContract.getTreeDocumentId(tree)
        val docUri = DocumentsContract.buildDocumentUriUsingTree(tree, docId)
        return displayName(docUri)
            ?: docId.substringAfterLast(':').substringAfterLast('/').ifBlank { "Storage" }
    }

    /** Walks the chosen folder and everything below it. Call from a background thread. */
    fun scan(scope: CoroutineScope, tree: Uri, onProgress: (String) -> Unit): List<Candidate> {
        val out = ArrayList<Candidate>()
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        walk(scope, tree, rootId, listOf(rootName(tree)), out, onProgress)
        return out
    }

    private fun walk(
        scope: CoroutineScope,
        tree: Uri,
        parentId: String,
        path: List<String>,
        out: MutableList<Candidate>,
        onProgress: (String) -> Unit,
    ) {
        scope.ensureActive()

        val files = ArrayList<Entry>()
        val dirs = ArrayList<Entry>()
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parentId)
        try {
            resolver.query(
                childrenUri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_MIME_TYPE,
                ),
                null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2)
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        dirs.add(Entry(id, name))
                    } else {
                        files.add(Entry(id, name))
                    }
                }
            }
        } catch (e: Exception) {
            return   // folder could not be read; skip it
        }

        val videos = files.filter { Naming.isVideo(it.name) }
        if (videos.isNotEmpty()) {
            onProgress(path.joinToString(" / "))
            val show = Naming.showName(path)
            if (show.isNotBlank()) {
                val dirNames = HashSet<String>()
                files.forEach { dirNames.add(it.name.lowercase()) }
                dirs.forEach { dirNames.add(it.name.lowercase()) }
                val dirKey = tree.toString() + "|" + parentId
                val dirLabel = path.joinToString(" / ")
                for (v in videos.sortedBy { it.name }) {
                    val se = Naming.parseSeasonEpisode(v.name) ?: continue
                    out.add(
                        Candidate(
                            id = nextId.getAndIncrement(),
                            docUri = DocumentsContract.buildDocumentUriUsingTree(tree, v.docId),
                            dirKey = dirKey,
                            dirLabel = dirLabel,
                            show = show,
                            oldName = v.name,
                            newName = Naming.buildNewName(show, se.first, se.second, v.name),
                            season = se.first,
                            episode = se.second,
                            dirNames = dirNames,
                        )
                    )
                }
            }
        }

        for (d in dirs.sortedBy { it.name }) {
            walk(scope, tree, d.docId, path + d.name, out, onProgress)
        }
    }

    class RenameResult(
        val ok: Boolean,
        val text: String,
        val newUri: Uri? = null,
        val finalName: String? = null,
        val newSmbPath: String? = null,
    )

    private fun fail(text: String) = RenameResult(false, text)

    /**
     * Renames one file and then checks that the new name really is on the file.
     * Never overwrites: a name that already exists is skipped.
     */
    fun rename(c: Candidate): RenameResult {
        val newLower = c.newName.lowercase()
        val oldLower = c.oldName.lowercase()
        if (newLower in c.dirNames && newLower != oldLower) {
            return fail("A file with that name already exists")
        }

        val before = displayName(c.docUri)
            ?: return fail("Can't see this file any more (moved, deleted or access lost). Scan again.")
        if (before == c.newName) {
            return RenameResult(true, "Already named correctly", c.docUri, before)
        }

        val result: Uri? = try {
            DocumentsContract.renameDocument(resolver, c.docUri, c.newName)
        } catch (e: SecurityException) {
            return fail("No write access to this folder. Remove it, add it again and allow access when Android asks.")
        } catch (e: UnsupportedOperationException) {
            return fail("This storage does not support renaming")
        } catch (e: FileNotFoundException) {
            return fail("File not found (moved or deleted). Scan again.")
        } catch (e: Exception) {
            return fail(e.message?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName)
        }

        // Verify instead of trusting the return value.
        val actual = if (result != null) displayName(result) else null
        val oldStill = displayName(c.docUri)
        if (actual == null && oldStill == c.oldName) {
            return fail(
                if (result == null) "This storage does not allow renaming"
                else "Android said OK but the file name did not change"
            )
        }
        c.dirNames.remove(oldLower)
        c.dirNames.add((actual ?: c.newName).lowercase())
        val finalName = actual ?: c.newName
        val text = if (finalName != c.newName) "Saved as $finalName" else "Renamed"
        return RenameResult(true, text, result ?: c.docUri, finalName)
    }
}

package com.lumen.app.domain.usecase

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.lumen.app.data.db.dao.RenameDao
import com.lumen.app.data.fs.ExternalAccessOffers
import com.lumen.app.data.fs.LumenPdfsFolder
import com.lumen.app.data.fs.PdfFile
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.fs.isInAndroidsTrash
import com.lumen.app.data.fs.libraryTreeCoversDoc
import com.lumen.app.data.fs.savePdfCopy
import com.lumen.app.data.repository.LibraryRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject

/**
 * Copies a PDF from another app into `Download/Lumen-pdfs` because the user asked for it.
 * That folder is a library folder like any other. The copy takes over what Lumen has of the
 * PDF (its text, bookmarks and reading page), so nothing is read or recognised twice.
 */
// @spec LIB-SAVE-001, LIB-SAVE-002, LIB-SAVE-003, LIB-SAVE-004
class SaveToLumenPdfsUseCase @Inject constructor(
    @ApplicationContext private val context: Context,
    private val safRepository: SafRepository,
    private val libraryRepository: LibraryRepository,
    private val externalDocuments: ExternalDocuments,
    private val renameDao: RenameDao,
    private val indexLibrary: IndexLibraryUseCase,
) {
    sealed class Result {
        /** [uri] is the copy; [wasThere] when the folder already held this very file. */
        data class Saved(val uri: String, val wasThere: Boolean) : Result()
        /** Lumen may not write there yet, or the folder is gone: ask the user for it. */
        object NeedsFolder : Result()
        object WrongFolder : Result()
        object Failed : Result()
    }

    private val resolver get() = context.contentResolver

    /** [picked] is the folder the user has just allowed in Android's folder screen. */
    suspend operator fun invoke(original: Uri, filename: String, picked: Uri? = null): Result =
        withContext(Dispatchers.IO) { oneAtATime.withLock { save(original, filename, picked) } }

    private suspend fun save(original: Uri, filename: String, picked: Uri?): Result {
        // A save that was still running can have moved it, and ended the permission. An address
        // that can be read counts for itself: apps use it again for their next PDF.
        val moved = externalDocuments.movedTo.value[original.toString()]?.takeIf {
            runCatching { resolver.openFileDescriptor(original, "r")!!.close() }.isFailure
        }
        if (moved != null && libraryRepository.folders.first().any { libraryTreeCoversDoc(it.toString(), moved) }) {
            return Result.Saved(moved, wasThere = true)
        }
        val source = moved?.let(Uri::parse) ?: original

        if (picked != null) {
            if (!picked.isSaveFolder()) return Result.WrongFolder
            // A folder around it that is in the library already lists its files.
            // @spec LIB-DUP-001
            if (libraryFolder().let { it == null || it == picked }) libraryRepository.addFolder(picked)
            else safRepository.takeTree(picked)
        }
        val folder = libraryFolder() ?: return Result.NeedsFolder
        // Read-only when an older version of Lumen added it.
        val writable = listOfNotNull(folder, picked, FOLDER).firstOrNull { safRepository.hasWritePermission(it) }
            ?: return Result.NeedsFolder
        val dir = existingDir(writable) ?: return Result.NeedsFolder

        val saved = existingCopy(source, writable, dir)
        val copy = saved ?: create(source, filename, writable, dir)
        var uri: Uri? = null
        if (copy != null) {
            // The way the folder pass will list it.
            uri = DocumentsContract.buildDocumentUriUsingTree(
                folder, (dirIn(folder) ?: dir) + "/" + copy.substringAfterLast('/'),
            )
            if (saved == null) {
                // A deleted file of this name can have left a title, bookmarks and a page.
                // @spec LIB-SAVE-002
                renameDao.forgetLeftovers(uri.toString())
                safRepository.rewriteLastPage(source.toString(), uri.toString())
            }
            externalDocuments.becomes(
                source.toString(),
                externalDocuments.describe(uri, filename) ?: PdfFile(uri, filename, 0L, 0L),
                folder.toString(),
            )
        }
        // Also when it failed: the folder may be new, with PDFs of its own.
        indexLibrary.again(folder)
        return uri?.let { Result.Saved(it.toString(), wasThere = saved != null) } ?: Result.Failed
    }

    // Shared storage ignores letter case: a "lumen-pdfs" the user made is this folder.
    // @spec LIB-SAVE-005
    private fun Uri.isSaveFolder() = authority == FOLDER.authority &&
        DocumentsContract.getTreeDocumentId(this).equals(LumenPdfsFolder.DOCUMENT_ID, ignoreCase = true)

    private suspend fun libraryFolder(): Uri? =
        libraryRepository.folders.first().firstOrNull { it.isSaveFolder() && libraryRepository.hasPermissionFor(it) }
            ?: libraryRepository.closestFolderAround(FOLDER)

    /** The document id of the folder inside [tree] as Android spells it, which compares ids
     *  exactly; null when it is not there. */
    private fun dirIn(tree: Uri): String? = runCatching {
        val self = if (tree.isSaveFolder()) {
            DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        } else {
            DocumentsContract.buildChildDocumentsUriUsingTree(tree, DOWNLOAD)
        }
        resolver.query(self, arrayOf(Document.COLUMN_DOCUMENT_ID), null, null, null)?.use { c ->
            generateSequence { if (c.moveToNext()) c.getString(0) else null }
                .firstOrNull { it.equals(LumenPdfsFolder.DOCUMENT_ID, ignoreCase = true) }
        }
    }.getOrNull()

    /** [dirIn], after making the folder where it is missing. */
    private fun existingDir(tree: Uri): String? {
        dirIn(tree)?.let { return it }
        if (Build.VERSION.SDK_INT >= 29) LumenPdfsFolder.ensureExists(context)
        return dirIn(tree) ?: runCatching {
            // Possible when the library folder is Download itself.
            val parent = DocumentsContract.buildDocumentUriUsingTree(tree, DOWNLOAD)
            DocumentsContract.createDocument(resolver, parent, Document.MIME_TYPE_DIR, LumenPdfsFolder.FOLDER_NAME)
                ?.let { DocumentsContract.getDocumentId(it) }
        }.getOrNull()
    }

    /** The document id of a PDF in the folder with exactly the bytes of [source]. */
    // @spec LIB-SAVE-003
    private fun existingCopy(source: Uri, tree: Uri, dir: String): String? = runCatching {
        val size = resolver.openFileDescriptor(source, "r")?.use { it.statSize } ?: 0L
        if (size <= 0) return null
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, dir)
        val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_SIZE, Document.COLUMN_DISPLAY_NAME)
        val sameSize = mutableListOf<String>()
        resolver.query(children, columns, null, null, null)?.use {
            while (it.moveToNext()) {
                val name = it.getString(2).orEmpty()
                if (it.getLong(1) == size && name.endsWith(".pdf", ignoreCase = true) && !isInAndroidsTrash(name)) {
                    sameSize += it.getString(0)
                }
            }
        }
        sameSize.firstOrNull {
            externalDocuments.sameContents(source, DocumentsContract.buildDocumentUriUsingTree(tree, it)) == true
        }
    }.getOrNull()

    // Written under a name no folder pass takes for a PDF, so that a copy cut off with the
    // app never looks finished. Android adds "(1)" when a different file has the real name.
    // @spec LIB-SAVE-003
    private fun create(source: Uri, filename: String, tree: Uri, dir: String): String? {
        val name = filename.ifBlank { "PDF" }.let { if (it.endsWith(".pdf", ignoreCase = true)) it else "$it.pdf" }
        val folder = DocumentsContract.buildDocumentUriUsingTree(tree, dir)
        deleteCutOffCopies(tree, dir)
        val part = runCatching {
            DocumentsContract.createDocument(resolver, folder, "application/octet-stream", name + PART)
        }.getOrNull() ?: return null
        return runCatching {
            check(savePdfCopy(resolver, source, part))
            DocumentsContract.getDocumentId(DocumentsContract.renameDocument(resolver, part, name)!!)
        }.getOrElse {
            runCatching { DocumentsContract.deleteDocument(resolver, part) }
            null
        }
    }

    // One save runs at a time, so any that is there now was left behind.
    private fun deleteCutOffCopies(tree: Uri, dir: String) {
        runCatching {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, dir)
            val columns = arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME)
            resolver.query(children, columns, null, null, null)?.use {
                while (it.moveToNext()) if (it.getString(1).orEmpty().endsWith(PART)) {
                    DocumentsContract.deleteDocument(
                        resolver, DocumentsContract.buildDocumentUriUsingTree(tree, it.getString(0)),
                    )
                }
            }
        }
    }

    companion object {
        private val oneAtATime = Mutex()
        private const val PART = ".lumen-part"
        private val DOWNLOAD = LumenPdfsFolder.DOCUMENT_ID.substringBeforeLast('/')

        val FOLDER: Uri = DocumentsContract.buildTreeDocumentUri(
            ExternalAccessOffers.EXTERNAL_STORAGE_AUTHORITY, LumenPdfsFolder.DOCUMENT_ID,
        )
    }
}

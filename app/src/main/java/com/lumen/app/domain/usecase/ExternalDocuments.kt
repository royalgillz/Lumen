package com.lumen.app.domain.usecase

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import com.lumen.app.data.db.dao.DocumentDao
import com.lumen.app.data.db.dao.ExternalOpenDao
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.fs.DocumentLocations
import com.lumen.app.data.fs.PdfFile
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.domain.model.ExternalOpensGate
import com.lumen.app.worker.IndexWorker
import com.lumen.app.worker.needsIndexing
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import javax.inject.Inject
import javax.inject.Singleton

/**
 * PDFs from other apps that Lumen keeps: a temporary `documents` row, an `external_opens`
 * row and the permission to read that one file, which always leave together. The file, its
 * bookmarks and its reading position are never deleted.
 *
 * [forget], [handOver], [moved] and [markOpened] need the caller to hold [ExternalOpensGate],
 * which is not reentrant; the other functions take it themselves.
 */
@Singleton
class ExternalDocuments @Inject constructor(
    @ApplicationContext private val context: Context,
    private val documentDao: DocumentDao,
    private val externalOpenDao: ExternalOpenDao,
    private val safRepository: SafRepository,
    private val workManager: WorkManager,
) {

    /** Old to new address of the PDFs that moved since the app started. A viewer may still
     *  show the old one; what the user does there belongs to the new one. */
    // @spec LIB-EXT-025
    private val _movedTo = MutableStateFlow<Map<String, String>>(emptyMap())
    val movedTo: StateFlow<Map<String, String>> = _movedTo.asStateFlow()

    fun moved(from: String, to: String) = _movedTo.update { it - to + (from to to) }

    /** [uri] is being opened anew: it stands for itself again. */
    fun forgetMove(uri: String) = _movedTo.update { it - uri }

    /** Old and new address of each PDF a folder pass has handed over. */
    // @spec VIEW-EXT-012
    private val _handedOver = MutableSharedFlow<Pair<String, String>>(extraBufferCapacity = 8)
    val handedOver: SharedFlow<Pair<String, String>> = _handedOver.asSharedFlow()

    // @spec LIB-REC-007, LIB-EXT-019
    suspend fun forget(uri: String) {
        workManager.cancelUniqueWork("index_external_$uri")
        externalOpenDao.delete(uri)
        documentDao.deleteEphemeral(uri)
        safRepository.releasePersistedRead(uri)
    }

    /** "Remove from Lumen". */
    // @spec LIB-EXT-023
    suspend fun remove(uri: String) = ExternalOpensGate.mutex.withLock { forget(uri) }

    /** Forgets what has not been opened for 7 days. A PDF another app handed over since
     *  then is being opened right now, which starts its 7 days again. */
    // @spec LIB-EXT-004, LIB-EXT-015
    suspend fun forgetExpired(now: Long) {
        val openedBefore = now - IndexWorker.EPHEMERAL_TTL_MS
        ExternalOpensGate.mutex.withLock {
            documentDao.expiredExternalUris(now, openedBefore)
                .filterNot { safRepository.receivedSince(it, openedBefore) }
                .forEach { forget(it) }
        }
    }

    /** Reads the PDFs whose reading was stopped: no folder pass covers them. [policy] REPLACE
     *  also restarts one that waits for its next try. */
    // @spec LIB-IDX-026, LIB-IDX-027
    suspend fun readUnfinished(policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) = externalOpenDao.lastingOpens()
        .filter { open ->
            val row = documentDao.getByUri(open.docUri)
            !open.accessLost && (row == null || row.ephemeralExpiresAt != null &&
                // Another file under the same address, opened while reading was paused.
                (row.status in setOf(DocumentEntity.STATUS_PENDING, DocumentEntity.STATUS_INDEXING) ||
                    row.status == DocumentEntity.STATUS_INDEXED && fileChanged(open.docUri)))
        }
        .forEach {
            workManager.enqueueUniqueWork(
                "index_external_${it.docUri}",
                policy,
                IndexWorker.buildExternalRequest(Uri.parse(it.docUri), it.displayName, openedAt = it.lastOpenedAt),
            )
        }

    /**
     * Lets the PDFs that no longer open leave quietly, so that nothing offers a dead entry.
     * One whose permission has ended is forgotten. One that Lumen may read but that is not
     * there is only hidden: its memory card can come back.
     */
    // @spec LIB-EXT-027
    suspend fun dropUnreachable() = withContext(Dispatchers.IO) {
        for (open in externalOpenDao.lastingOpens()) {
            val uri = Uri.parse(open.docUri)
            if (isThere(uri) != open.accessLost) continue
            ExternalOpensGate.mutex.withLock {
                when {
                    // Asked again: it can have been opened anew since.
                    isThere(uri) -> {
                        externalOpenDao.markPersisted(open.docUri)
                        // Its text went when it was hidden.
                        workManager.enqueueUniqueWork(
                            "index_external_${open.docUri}",
                            ExistingWorkPolicy.KEEP,
                            IndexWorker.buildExternalRequest(uri, open.displayName, openedAt = open.lastOpenedAt),
                        )
                    }
                    safRepository.mayRead(uri) -> {
                        documentDao.deleteEphemeral(open.docUri)
                        externalOpenDao.markAccessLost(open.docUri)
                    }
                    else -> forget(open.docUri)
                }
            }
        }
    }

    // Listed first: opening a file in the cloud can download it.
    private fun isThere(uri: Uri): Boolean = runCatching {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val size = c.getColumnIndex(OpenableColumns.SIZE)
            c.moveToFirst() && size >= 0 && c.getLong(size) > 0
        }
    }.getOrNull() == true || runCatching {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { } != null
    }.getOrDefault(false)

    /** What the app that owns [uri] says about the file; null when it cannot be read any more. */
    // shortcut: many of these apps report no time, so a new file of exactly the same size at
    // the same address counts as unchanged; compare a checksum if that ever shows up.
    fun describe(uri: Uri, fallbackName: String?): PdfFile? = runCatching {
        // No projection: some providers fail on a column they don't have.
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (!c.moveToFirst()) return@use null
            fun col(name: String) = c.getColumnIndex(name).takeIf { it >= 0 && !c.isNull(it) }
            PdfFile(
                uri = uri,
                filename = col(OpenableColumns.DISPLAY_NAME)?.let(c::getString)?.takeIf { it.isNotBlank() }
                    ?: fallbackName ?: "PDF",
                lastModified = col(DocumentsContract.Document.COLUMN_LAST_MODIFIED)?.let(c::getLong) ?: 0L,
                sizeBytes = col(OpenableColumns.SIZE)?.let(c::getLong)
                    ?: context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize.coerceAtLeast(0L) }
                    ?: 0L,
            )
        }
    }.getOrNull() ?: runCatching {
        // An app that hands out the file but lists nothing about it.
        context.contentResolver.openFileDescriptor(uri, "r")?.use {
            PdfFile(uri, fallbackName ?: "PDF", lastModified = 0L, sizeBytes = it.statSize.coerceAtLeast(0L))
        }
    }.getOrNull()

    /** Whether the file at [uri] is no longer the one whose text is stored: apps reuse an
     *  address for the next PDF. */
    // @spec LIB-EXT-016
    suspend fun fileChanged(uri: String): Boolean = withContext(Dispatchers.IO) {
        val stored = documentDao.getByUri(uri) ?: return@withContext false
        describe(Uri.parse(uri), null)?.let { needsIndexing(stored, it, redoBefore = 0L) } ?: false
    }

    /** [to] is the same PDF and stays: it gets what the user attached to [from], which goes. */
    // @spec LIB-EXT-003, LIB-EXT-022
    suspend fun handOver(from: String, to: String) {
        if (from == to) return
        val opened = lastOpened(from)
        val newer = opened > lastOpened(to)
        // No folder: only a library row can move to one.
        documentDao.moveUserData(from, to, newTree = "")
        moved(from, to)
        if (newer) documentDao.markOpened(to, opened)
        try {
            if (newer || safRepository.getLastPage(to) == null) safRepository.mergeLastPage(from, to)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Losing the page is better than keeping the PDF twice.
        }
        forget(from)
    }

    /** The user opened [uri], a library file or a kept PDF, perhaps under another address. */
    // @spec LIB-EXT-004, VIEW-EXT-011
    suspend fun markOpened(uri: String, now: Long) {
        if (documentDao.markOpened(uri, now) > 0) return
        documentDao.setEphemeralExpiry(uri, now + IndexWorker.EPHEMERAL_TTL_MS)
        externalOpenDao.getByUri(uri)?.let { open ->
            if (open.persisted) safRepository.keepRead(Uri.parse(uri), IndexWorker.EPHEMERAL_TTL_MS)
            externalOpenDao.recordOpen(open.copy(lastOpenedAt = now)).forEach { forget(it) }
        }
    }

    /** The user saved [from] as [copy], a file in the library folder [treeUri]: the text Lumen
     *  read, and everything the user attached, belongs to the copy from now on. */
    // @spec LIB-SAVE-002
    suspend fun becomes(from: String, copy: PdfFile, treeUri: String) = ExternalOpensGate.mutex.withLock {
        val to = copy.uri.toString()
        workManager.cancelUniqueWork("index_external_$from")
        documentDao.moveToLibrary(from, to, treeUri, copy.filename, copy.lastModified, copy.sizeBytes, System.currentTimeMillis())
        // Without text of the same file, the next folder pass reads it.
        documentDao.addMissing(
            listOf(
                DocumentEntity(
                    uri = to,
                    filename = copy.filename,
                    treeUri = treeUri,
                    lastModified = copy.lastModified,
                    sizeBytes = copy.sizeBytes,
                )
            )
        )
        handOver(from, to)
    }

    private suspend fun lastOpened(uri: String): Long = maxOf(
        documentDao.getByUri(uri)?.lastOpenedAt ?: 0L,
        externalOpenDao.getByUri(uri)?.lastOpenedAt ?: 0L,
    )

    /**
     * What the user attached to a file of the library folder [treeUri] that another app opened
     * before the folder listed it. Lumen could read such a file already, so it was not kept.
     */
    // @spec LIB-EXT-028
    suspend fun handOverUserData(treeUri: String) {
        val attached = (
            documentDao.userDataUris() + externalOpenDao.getAllUris() +
                safRepository.lastPages.first().keys.map { Uri.decode(it) }
            )
            .distinct()
            .filter { Uri.parse(it).pathSegments.firstOrNull() == "document" }
        if (attached.isEmpty()) return
        val files = documentDao.getByTreeUri(treeUri).associateBy { DocumentLocations.documentIdOf(it.uri) }
        for (uri in attached) {
            val file = files[DocumentLocations.documentIdOf(uri) ?: continue] ?: continue
            if (classifyKeepAccessPick(uri, file.uri) != KeepAccessPick.SAME_DOCUMENT) continue
            val moved = ExternalOpensGate.mutex.withLock {
                // A kept PDF is handed over once its text is read.
                (documentDao.getByUri(uri) == null).also { if (it) handOver(uri, file.uri) }
            }
            if (moved) _handedOver.emit(uri to file.uri)
        }
    }

    /** Hands every kept PDF that the library folder [treeUri] has indexed too over to that folder. */
    // @spec LIB-EXT-022
    suspend fun handOverTo(treeUri: String) {
        val kept = documentDao.ephemeralDocuments()
        if (kept.isEmpty()) return
        val inFolder = documentDao.getByTreeUri(treeUri)
        for (doc in kept) {
            // One that can be searched never gives way to a copy that failed.
            val rows = inFolder.filter {
                it.status == DocumentEntity.STATUS_INDEXED || it.status == DocumentEntity.STATUS_ENCRYPTED ||
                    it.status == DocumentEntity.STATUS_ERROR && doc.status == DocumentEntity.STATUS_ERROR
            }
            val same = rows.firstOrNull {
                classifyKeepAccessPick(doc.uri, it.uri) != KeepAccessPick.DIFFERENT_DOCUMENT
            } ?: rows.firstOrNull {
                doc.sizeBytes > 0 && it.sizeBytes == doc.sizeBytes &&
                    sameContents(Uri.parse(doc.uri), Uri.parse(it.uri)) == true
            } ?: continue
            ExternalOpensGate.mutex.withLock { handOver(doc.uri, same.uri) }
            _handedOver.emit(doc.uri to same.uri)
        }
    }

    /** A document Lumen has with exactly the contents of [uri]. Reads whole files, so
     *  never call it while holding the gate. */
    // @spec VIEW-EXT-011
    suspend fun searchableCopyOf(uri: Uri): String? = withContext(Dispatchers.IO) {
        val size = runCatching {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize }
        }.getOrNull() ?: 0L
        if (size <= 0) return@withContext null
        documentDao.urisOfSize(size, uri.toString())
            .firstOrNull { sameContents(uri, Uri.parse(it)) == true }
    }

    /** Whether both files hold the same bytes; null when one of them cannot be read. */
    // @spec LIB-EXT-017
    fun sameContents(a: Uri, b: Uri): Boolean? = try {
        open(a)?.use { left ->
            open(b)?.use { right ->
                // Byte by byte: how much one read returns differs between providers.
                var byte = left.read()
                while (byte >= 0 && byte == right.read()) byte = left.read()
                byte < 0 && right.read() < 0
            }
        }
    } catch (_: Exception) {
        null
    }

    private fun open(uri: Uri): BufferedInputStream? =
        context.contentResolver.openInputStream(uri)?.let { BufferedInputStream(it, 65_536) }
}

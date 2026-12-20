package com.lumen.app.worker

import android.app.ActivityManager
import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.hilt.work.HiltWorker
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.lumen.app.data.db.dao.DocumentDao
import com.lumen.app.data.db.dao.PageDao
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.fs.PdfFile
import com.lumen.app.data.fs.PdfScanner
import com.lumen.app.data.fs.caseRenameTempTarget
import com.lumen.app.data.ocr.OcrBusyException
import com.lumen.app.data.repository.LibraryRepository
import com.lumen.app.domain.usecase.ExternalDocuments
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.runningFold

@HiltWorker
class IndexWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted workerParams: WorkerParameters,
    private val pdfScanner: PdfScanner,
    private val documentIndexer: DocumentIndexer,
    private val documentDao: DocumentDao,
    private val pageDao: PageDao,
    private val libraryRepository: LibraryRepository,
    private val externalDocuments: ExternalDocuments,
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result = try {
        runPass()
    } catch (e: CancellationException) {
        // Stopped because its folder was removed: a document this pass was just writing
        // may have missed the deletion.
        // @spec LIB-IDX-015
        inputData.getString(KEY_FOLDER_URI)?.let { folder ->
            withContext(NonCancellable) { libraryRepository.dropIfRemoved(folder) }
        }
        throw e
    }

    private suspend fun runPass(): Result = withContext(Dispatchers.IO) {
        // Left by a process that died: this pass has not begun on anything yet.
        // @spec LIB-IDX-026
        inputData.getString(KEY_FOLDER_URI)?.let { documentDao.stopReadingFolder(it) }
        inputData.getString(KEY_EXTERNAL_DOC_URI)?.let { documentDao.stopReading(it) }

        // One gate for everything that starts reading by itself.
        // @spec LIB-IDX-026
        if (libraryRepository.readingPaused.first()) {
            // Listed all the same, so that Lumen knows it has this PDF.
            // @spec LIB-EXT-029
            inputData.getString(KEY_EXTERNAL_DOC_URI)?.let { listExternalDocument(Uri.parse(it)) }
            return@withContext Result.success()
        }
        context.getSystemService(NotificationManager::class.java).cancel(PAUSED_NOTIFICATION_ID)

        // Single-document ephemeral mode: an external VIEW-intent doc whose
        // grant persists gets indexed alone, under a rolling TTL. No folder is
        // involved, so none of the folder machinery below may run.
        // @spec LIB-EXT-014
        inputData.getString(KEY_EXTERNAL_DOC_URI)?.let { externalUri ->
            return@withContext indexExternalDocument(Uri.parse(externalUri))
        }

        val folderUri = inputData.getString(KEY_FOLDER_URI)
            ?.let { Uri.parse(it) }
            ?: return@withContext Result.failure()
        val redoRequestedAt = inputData.getLong(KEY_REDO_BEFORE, 0L)
        val redoOnly = inputData.getString(KEY_REDO_ONLY_URI)
        fun redoBefore(uri: String) = if (redoOnly == null || redoOnly == uri) redoRequestedAt else 0L
        // A re-index also gives failed documents another chance, but only once per
        // request: a file that kills the app must not get one on every restart.
        // @spec LIB-IDX-010
        if (redoRequestedAt > 0 && runAttemptCount == 0) {
            documentDao.getByTreeUri(folderUri.toString())
                .filter { it.status == DocumentEntity.STATUS_ERROR && redoBefore(it.uri) > 0 }
                .forEach { documentDao.requestReindex(it.id) }
        }

        // Every normal folder pass starts by sweeping expired external docs —
        // a cheap no-op when nothing expired, and it keeps TTL enforcement
        // from depending on any single trigger point.
        // @spec LIB-EXT-015
        externalDocuments.forgetExpired(System.currentTimeMillis())

        if (!showProgress("Scanning for PDFs…")) return@withContext Result.retry()

        // @spec LIB-DUP-002
        val nested = libraryRepository.foldersInside(folderUri)
        val listedAt = System.currentTimeMillis()
        val scanned = try {
            pdfScanner.scanTree(folderUri, skip = nested)
        } catch (e: Exception) {
            // Its memory card can be back at the next start of the app, not only in six hours.
            // @spec NAV-024
            libraryRepository.setLastAutoRescanAt(0L)
            return@withContext Result.failure()
        }
        // @spec LIB-REN-015 — finish interrupted two-step case renames first, so
        // the loop and the vanished-cleanup `seen` set hold the final URIs.
        val pdfs = scanned.files.map { recoverInterruptedCaseRename(it) }

        // Before the reading, so that files deleted from the phone leave the index
        // even when a long pass is stopped.
        // @spec LIB-IDX-022
        if (scanned.complete) {
            // @spec SEARCH-STAT-011
            libraryRepository.setLastListedAt(listedAt)
            libraryRepository.removeVanishedDocuments(folderUri, pdfs.map { it.uri.toString() }.toSet(), nested, listedAt)
        }

        val rows = documentDao.getByTreeUri(folderUri.toString()).associateBy { it.uri }
        val todo = pdfs.filter { needsIndexing(rows[it.uri.toString()], it, redoBefore(it.uri.toString())) }

        // Every file is listed before the first is read, so the Library shows the real total.
        // @spec LIB-IDX-018
        documentDao.addMissing(
            todo.map {
                DocumentEntity(
                    uri = it.uri.toString(),
                    filename = it.filename,
                    treeUri = folderUri.toString(),
                    lastModified = it.lastModified,
                    sizeBytes = it.sizeBytes,
                )
            }
        )

        externalDocuments.handOverUserData(folderUri.toString())

        var finished = pdfs.size - todo.size
        suspend fun read(pdf: PdfFile, textOnly: Boolean): Read {
            setProgress(workDataOf(KEY_PROGRESS to finished, KEY_TOTAL to pdfs.size))
            if (!showProgress("${finished + 1} / ${pdfs.size}: ${pdf.filename}")) return Read.BUSY
            val read = indexOne(pdf, folderUri.toString(), redoBefore(pdf.uri.toString()), textOnly = textOnly)
            if (read == Read.DONE) finished++
            return read
        }

        // A PDF's own text takes moments, recognising a scanned page takes seconds. So first
        // the text of every new file, then the scans, shortest first. A file that is indexed
        // is read in one go, so that it leaves the search only for its own turn. Whatever the
        // app died on goes last of all, so it cannot hold up the other files.
        // @spec LIB-IDX-019, LIB-IDX-016
        val scans = pageDao.scannedPages(folderUri.toString()).map { it.uri }.toSet()
        fun diedOn(pdf: PdfFile) = (rows[pdf.uri.toString()]?.indexAttempts ?: 0) > 0
        val textFirst = todo.filter {
            val uri = it.uri.toString()
            uri !in scans && rows[uri]?.status != DocumentEntity.STATUS_INDEXED && !diedOn(it)
        }
        val waiting = mutableListOf<PdfFile>()
        for (pdf in textFirst) {
            when (read(pdf, textOnly = true)) {
                Read.DONE -> Unit
                Read.TEXT_ONLY -> waiting += pdf
                Read.BUSY -> return@withContext Result.retry()
            }
        }

        val pages = pageDao.scannedPages(folderUri.toString()).associate { it.uri to it.pages }
        val rest = (todo - textFirst.toSet() + waiting)
            .sortedWith(compareBy({ diedOn(it) }, { pages[it.uri.toString()] ?: 0 }))
        for (pdf in rest) if (read(pdf, textOnly = false) == Read.BUSY) return@withContext Result.retry()

        // Last, so that a kept PDF stays in search while the folder is being read.
        // @spec LIB-EXT-022
        externalDocuments.handOverTo(folderUri.toString())
        Result.success()
    }

    private enum class Read {
        DONE,
        /** Its pages still have to be recognised. */
        TEXT_ONLY,
        /** Text recognition has stopped responding, or Android refused the notification: the
         *  whole pass must wait. */
        BUSY,
    }

    /** Indexes one file; a failure marks that file, unless it is indexed, and the pass goes on. */
    // @spec LIB-IDX-007, LIB-IDX-008
    private suspend fun indexOne(
        pdf: PdfFile,
        treeUri: String,
        redoBefore: Long = 0L,
        ephemeralExpiresAt: Long? = null,
        textOnly: Boolean = false,
    ): Read {
        val uri = pdf.uri.toString()
        val failure = try {
            // Reading an indexed file again first drops its stored text, so it must open.
            if (documentDao.getByUri(uri)?.status == DocumentEntity.STATUS_INDEXED) {
                context.contentResolver.openFileDescriptor(pdf.uri, "r")?.close()
                    ?: throw FileNotFoundException()
            }
            val done = documentIndexer.index(pdf, treeUri, redoBefore, ephemeralExpiresAt, textOnly)
            return if (done) Read.DONE else Read.TEXT_ONLY
        } catch (e: CancellationException) {
            // Paused or stopped: the Library must not show it as being read for days.
            // @spec LIB-IDX-026
            withContext(NonCancellable) { documentDao.stopReading(uri) }
            throw e
        } catch (e: Throwable) {
            // Out of memory included: it belongs to this file, not to the app.
            e
        }
        val busy = failure is OcrBusyException
        // Still indexed: it could not be opened, so it keeps what it has.
        documentDao.getByUri(uri)?.takeIf { it.status != DocumentEntity.STATUS_INDEXED }?.let {
            documentDao.updateStatus(it.id, if (busy) DocumentEntity.STATUS_PENDING else DocumentEntity.STATUS_ERROR)
        }
        return if (busy) Read.BUSY else Read.DONE
    }

    /**
     * Shows the notification and runs as a foreground service while that is allowed.
     * From the background Android refuses, and a refused attempt leaves WorkManager
     * believing the work is in the foreground: it then ignores the system's request to
     * stop. So don't try when it cannot work, and when it fails anyway return false:
     * the caller must end this run with a retry, which clears that state.
     */
    // @spec LIB-IDX-012
    private suspend fun showProgress(text: String): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val process = ActivityManager.RunningAppProcessInfo().also(ActivityManager::getMyMemoryState)
            if (SystemClock.elapsedRealtime() > foregroundAllowedUntil && (foregroundRefused ||
                    process.importance > ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE)
            ) {
                return true
            }
        }
        return try {
            setForeground(buildForegroundInfo(text))
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            // WorkManager throws one too for work that has just been stopped; that is no refusal.
            foregroundRefused = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException
            false
        }
    }

    /**
     * A file wearing the reserved case-rename temp suffix is a two-step rename
     * (LIB-REN-013) that died between steps: finish it so the name the user
     * chose — not the temp name — is what gets indexed. Runs before the index
     * loop so the vanished-document cleanup's `seen` set holds the final URIs.
     * On any failure (collision, provider refusal) the file indexes as-is.
     */
    // @spec LIB-REN-015
    private fun recoverInterruptedCaseRename(pdf: PdfFile): PdfFile {
        val target = caseRenameTempTarget(pdf.filename) ?: return pdf
        return runCatching {
            val newUri = DocumentsContract.renameDocument(context.contentResolver, pdf.uri, target)
                ?: return pdf
            pdf.copy(uri = newUri, filename = target)
        }.getOrDefault(pdf)
    }

    private fun externalExpiry() = inputData.getLong(KEY_OPENED_AT, System.currentTimeMillis()) + EPHEMERAL_TTL_MS

    // @spec LIB-EXT-029
    private suspend fun listExternalDocument(docUri: Uri) {
        val pdf = externalDocuments.describe(docUri, inputData.getString(KEY_EXTERNAL_DISPLAY_NAME)) ?: return
        val uri = docUri.toString()
        documentDao.addMissing(
            listOf(
                DocumentEntity(
                    uri = uri,
                    filename = pdf.filename,
                    lastModified = pdf.lastModified,
                    sizeBytes = pdf.sizeBytes,
                    ephemeralExpiresAt = externalExpiry(),
                )
            )
        )
        documentDao.setEphemeralExpiry(uri, externalExpiry())
    }

    /**
     * Ephemeral mode: index exactly one externally-opened document under a
     * rolling 7-day TTL. treeUri stays the '' sentinel so no folder-scoped
     * query can ever adopt or delete the row, and the vanished-document cleanup
     * never runs here (there is no folder whose contents could vanish).
     *
     * A permanent library row at the same URI is left untouched — stamping it
     * would demote a library document into the purge's reach. The TTL is
     * restamped explicitly after the pass because the re-index entity merge
     * deliberately carries an existing row's old expiry (LIB-EXT-003).
     */
    // @spec LIB-EXT-014
    private suspend fun indexExternalDocument(docUri: Uri): Result {
        val uriStr = docUri.toString()
        val existing = documentDao.getByUri(uriStr)
        if (existing != null && existing.ephemeralExpiresAt == null) {
            // Already a permanent library citizen; the folder machinery owns it.
            return Result.success()
        }

        // Access died between enqueue and run (or the provider is gone):
        // nothing was written, nothing to clean up.
        val pdf = externalDocuments.describe(docUri, inputData.getString(KEY_EXTERNAL_DISPLAY_NAME))
            ?: return Result.failure()
        if (!showProgress(pdf.filename)) return Result.retry()

        val expiresAt = externalExpiry()
        // Restamp an existing row UP FRONT: the re-index merge deliberately
        // carries the row's OLD expiry for the whole multi-minute pass, and a
        // concurrent purge trigger (every folder pass runs one) must never
        // reap the document the user just opened mid-index. Conditional in the
        // DAO — a permanent row cannot be stamped.
        // @spec LIB-EXT-004, LIB-EXT-014
        if (existing != null) documentDao.setEphemeralExpiry(uriStr, expiresAt)
        val read = indexOne(
            pdf,
            treeUri = "",
            redoBefore = inputData.getLong(KEY_REDO_BEFORE, 0L),
            ephemeralExpiresAt = expiresAt,
        )
        // Rolling TTL: whatever row survives this pass (fresh, merged, or skip-because-unchanged)
        // gets the full window. The DAO's ephemeral-only condition keeps a
        // permanent row from ever being demoted.
        // @spec LIB-EXT-004, LIB-EXT-014
        documentDao.setEphemeralExpiry(uriStr, expiresAt)
        return if (read == Read.BUSY) Result.retry() else Result.success()
    }

    private fun buildForegroundInfo(text: String): ForegroundInfo {
        val notification = readingNotification(
            applicationContext, "Indexing PDFs", text, ReadingButton.PAUSE, ReadingButton.STOP,
        )
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        /** Tag on every index request — the handle for cancelling all index work. */
        const val TAG = "index"
        /** Tag on the requests for one PDF of another app, which no folder count includes. */
        const val EXTERNAL_TAG = "index_external"
        const val KEY_FOLDER_URI = "folder_uri"
        const val KEY_PROGRESS = "progress"
        const val KEY_TOTAL = "total"
        /** When a re-index was asked for; documents finished before it are read again. */
        const val KEY_REDO_BEFORE = "redo_before"
        /** Limits [KEY_REDO_BEFORE] to one document of the folder. */
        const val KEY_REDO_ONLY_URI = "redo_only_uri"
        /** Presence switches the worker into single-document ephemeral mode. */
        const val KEY_EXTERNAL_DOC_URI = "external_doc_uri"
        /** When the document was last opened: its 7 days start there. */
        const val KEY_OPENED_AT = "opened_at"
        /** Fallback filename when the provider won't answer a name query. */
        const val KEY_EXTERNAL_DISPLAY_NAME = "external_display_name"

        /** Rolling lifetime of an ephemeral external document's index rows. */
        // @spec LIB-EXT-004
        const val EPHEMERAL_TTL_MS = 7L * 24 * 60 * 60 * 1000

        private const val REDO_TAG = "redo:"

        const val FOLDER_TAG = "folder:"
        private const val NOTIFICATION_ID = 1001

        /** Android refused the foreground service in this process; don't ask again. */
        @Volatile private var foregroundRefused = false

        /** Until then (elapsed realtime) Android allows it because the user tapped Resume. */
        @Volatile internal var foregroundAllowedUntil = 0L

        // Linear backoff: the default doubles, and an index interrupted a dozen times
        // would sit still for hours while the app says "Indexing…".
        // @spec LIB-IDX-012
        fun buildRequest(
            folderUri: Uri,
            force: Boolean = false,
            onlyDocUri: String? = null,
            redoBefore: Long = if (force) System.currentTimeMillis() else 0L,
        ): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<IndexWorker>()
                .setInputData(
                    workDataOf(
                        KEY_FOLDER_URI to folderUri.toString(),
                        KEY_REDO_BEFORE to redoBefore,
                        KEY_REDO_ONLY_URI to onlyDocUri,
                    )
                )
                .addTag(TAG)
                .addTag("$FOLDER_TAG$folderUri")
                .apply { if (redoBefore > 0) addTag("$REDO_TAG$redoBefore ${onlyDocUri.orEmpty()}") }
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
                .build()

        /** What [sameRedo] needs of the [tags] of a re-index; null for an ordinary pass. */
        fun redoTag(tags: Set<String>): String? = tags.firstOrNull { it.startsWith(REDO_TAG) }

        /** Whether work with these [tags] re-indexes a whole folder, not one document. */
        fun redoesFolder(tags: Set<String>): Boolean = redoTag(tags)?.endsWith(' ') == true

        /** The re-index of [folderUri] that work with these [tags] was started for, once more;
         *  null for an ordinary pass. WorkManager tells the tags of waiting work, not its input. */
        // @spec LIB-IDX-010
        fun sameRedo(folderUri: Uri, tags: Set<String>): OneTimeWorkRequest? {
            val redo = redoTag(tags)?.removePrefix(REDO_TAG) ?: return null
            return buildRequest(
                folderUri,
                onlyDocUri = redo.substringAfter(' ').ifEmpty { null },
                redoBefore = redo.substringBefore(' ').toLong(),
            )
        }

        /** Single-document ephemeral request. Carries the shared [TAG] so the
         *  existing cancel-all-index-work and gating paths see it too. */
        // @spec LIB-EXT-014
        fun buildExternalRequest(
            docUri: Uri,
            displayName: String? = null,
            force: Boolean = false,
            openedAt: Long = System.currentTimeMillis(),
        ): OneTimeWorkRequest =
            OneTimeWorkRequestBuilder<IndexWorker>()
                .setInputData(
                    workDataOf(
                        KEY_EXTERNAL_DOC_URI to docUri.toString(),
                        KEY_EXTERNAL_DISPLAY_NAME to displayName,
                        KEY_OPENED_AT to openedAt,
                        KEY_REDO_BEFORE to if (force) System.currentTimeMillis() else 0L,
                    )
                )
                .addTag(TAG)
                .addTag(EXTERNAL_TAG)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
                .build()
    }
}

/** How far the reading of all folders is, as (finished, total); null before the first PDF.
 *  WorkManager forgets the numbers of a pass that ends, so they are kept here until no folder
 *  is being read: otherwise the count falls back when the first of two is done. */
// @spec SEARCH-STAT-005
internal fun Flow<List<WorkInfo>>.readingProgress(): Flow<Pair<Int, Int>?> =
    runningFold(emptyMap<String, Pair<Int, Int>>()) { seen, infos ->
        if (infos.none { it.state == WorkInfo.State.RUNNING && IndexWorker.EXTERNAL_TAG !in it.tags }) {
            return@runningFold emptyMap()
        }
        // A folder counts once: a second pass of it takes the place of the finished one.
        infos.sortedByDescending { it.state.isFinished }.mapNotNull { info ->
            val folder = info.tags.firstOrNull { it.startsWith(IndexWorker.FOLDER_TAG) } ?: info.id.toString()
            val total = info.progress.getInt(IndexWorker.KEY_TOTAL, 0)
            when (info.state) {
                WorkInfo.State.SUCCEEDED -> seen[folder]?.let { it.second to it.second }
                WorkInfo.State.RUNNING, WorkInfo.State.ENQUEUED ->
                    if (total > 0) info.progress.getInt(IndexWorker.KEY_PROGRESS, 0) to total else seen[folder]
                else -> null
            }?.let { folder to it }
        }.toMap()
    }.map { passes ->
        if (passes.isEmpty()) null else passes.values.sumOf { it.first } to passes.values.sumOf { it.second }
    }

/** Counts up each time the reading ends by itself, not when it was stopped, failed or waits. */
// @spec SEARCH-STAT-001
internal fun Flow<List<WorkInfo>>.finishedReadings(): Flow<Int> =
    runningFold(emptySet<UUID>() to 0) { (seen, count), infos ->
        val reading = infos.filter { it.isReading() }.map { it.id }
        if (reading.isNotEmpty()) return@runningFold seen + reading to count
        val ended = infos.filter { it.id in seen }
        val finished = ended.isNotEmpty() && ended.all { it.state == WorkInfo.State.SUCCEEDED }
        emptySet<UUID>() to if (finished) count + 1 else count
    }.map { it.second }.distinctUntilChanged()

/** Work that runs or is about to start, not work that waits for its next try. */
// @spec SEARCH-STAT-006
internal fun WorkInfo.isReading() =
    state == WorkInfo.State.RUNNING || state == WorkInfo.State.ENQUEUED && runAttemptCount == 0

/** Why work waits for its next try, as Android tells it; null while none does. */
// @spec SEARCH-STAT-009
internal fun List<WorkInfo>.waitingBecause(): Int? = firstOrNull { it.state == WorkInfo.State.ENQUEUED && it.runAttemptCount > 0 }
    ?.let { if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) it.stopReason else WorkInfo.STOP_REASON_NOT_STOPPED }

/** Whether a scanned file can be trusted as unchanged against its stored row.
 *  Providers that never populate COLUMN_LAST_MODIFIED report 0 — trusting
 *  0 == 0 would skip modified files forever, so a zero falls back to size
 *  equality. Same-size edits then slip through until the next forced re-index;
 *  re-extracting every file on every scan would cost far more than that misses.
 *  A FAT32 card stores local time, so a new time zone moves every file on it by
 *  whole quarter hours. */
// @spec LIB-IDX-003
internal fun sameFileContents(
    existingLastModified: Long,
    existingSize: Long,
    scannedLastModified: Long,
    scannedSize: Long,
): Boolean =
    if (scannedLastModified > 0) {
        val moved = abs(existingLastModified - scannedLastModified)
        moved == 0L || existingLastModified > 0 && scannedSize > 0 && existingSize == scannedSize &&
            moved <= TimeUnit.HOURS.toMillis(26) && moved % TimeUnit.MINUTES.toMillis(15) == 0L
    } else {
        scannedSize > 0 && existingSize == scannedSize
    }

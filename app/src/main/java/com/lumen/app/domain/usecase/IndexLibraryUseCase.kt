package com.lumen.app.domain.usecase

import android.net.Uri
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.await
import com.lumen.app.data.repository.LibraryRepository
import com.lumen.app.worker.IndexWorker
import kotlinx.coroutines.flow.first
import javax.inject.Inject

class IndexLibraryUseCase @Inject constructor(
    private val libraryRepository: LibraryRepository,
    private val workManager: WorkManager,
    private val externalDocuments: ExternalDocuments,
) {
    /** [policy] REPLACE also restarts a pass that waits for its next try. */
    suspend operator fun invoke(policy: ExistingWorkPolicy = ExistingWorkPolicy.KEEP) {
        libraryRepository.dropRemovedFolders()
        libraryRepository.folders.first().forEach { uri ->
            val name = "index_$uri"
            // An ordinary pass in its place would lose a re-index that waits.
            // @spec LIB-IDX-010
            val redo = if (policy != ExistingWorkPolicy.REPLACE) emptyList() else {
                workManager.getWorkInfosForUniqueWorkFlow(name).first()
                    .filterNot { it.state.isFinished }.mapNotNull { IndexWorker.sameRedo(uri, it.tags) }
            }
            enqueue(uri, policy, redo)
        }
    }

    /** Reads every file of [folder] again. Asked for twice, it goes on instead of starting over. */
    // @spec LIB-IDX-010
    suspend fun reindex(folder: Uri) {
        // @spec LIB-IDX-026
        resume()
        val unfinished = workManager.getWorkInfosForUniqueWorkFlow("index_$folder").first().filterNot { it.state.isFinished }
        val same = unfinished.filter { IndexWorker.redoesFolder(it.tags) }
        if (same.any { it.state == WorkInfo.State.RUNNING }) return
        val redo = if (same.isEmpty()) emptyList() else unfinished.mapNotNull { IndexWorker.sameRedo(folder, it.tags) }
        enqueue(folder, ExistingWorkPolicy.REPLACE, redo.ifEmpty { listOf(IndexWorker.buildRequest(folder, force = true)) })
    }

    private fun enqueue(folder: Uri, policy: ExistingWorkPolicy, redo: List<OneTimeWorkRequest>) {
        val name = "index_$folder"
        workManager.enqueueUniqueWork(name, policy, redo.firstOrNull() ?: IndexWorker.buildRequest(folder))
        redo.drop(1).forEach { workManager.enqueueUniqueWork(name, ExistingWorkPolicy.APPEND_OR_REPLACE, it) }
    }

    /** Nothing is read until [resume]. */
    // @spec LIB-IDX-026
    suspend fun pause() {
        val reindexes = libraryRepository.folders.first().flatMap { uri ->
            workManager.getWorkInfosForUniqueWorkFlow("index_$uri").first()
                .filterNot { it.state.isFinished }.mapNotNull { IndexWorker.redoTag(it.tags) }.map { "$uri\n$it" }
        }
        // First, so that a pass starting meanwhile sees it.
        libraryRepository.pauseReading(reindexes.toSet())
        workManager.cancelAllWorkByTag(IndexWorker.TAG).await()
    }

    /** Ends the reading under way; the next check reads the rest. */
    // @spec LIB-IDX-027
    suspend fun stop() {
        // A first reading can take longer than the time between two checks.
        libraryRepository.setLastAutoRescanAt(System.currentTimeMillis())
        workManager.cancelAllWorkByTag(IndexWorker.TAG).await()
    }

    /** Goes on where [pause] stopped; does nothing if reading is not paused. */
    // @spec LIB-IDX-026
    suspend fun resume() {
        val reindexes = libraryRepository.resumeReading() ?: return
        libraryRepository.folders.first().forEach { uri ->
            enqueue(uri, ExistingWorkPolicy.REPLACE, reindexes.filter { it.startsWith("$uri\n") }
                .mapNotNull { IndexWorker.sameRedo(uri, setOf(it.substringAfter('\n'))) })
        }
        externalDocuments.readUnfinished()
    }

    /** Reads the folder [treeUri] once more, after a running pass: that one has already
     *  listed the files and would miss a new one. */
    // @spec LIB-EXT-017
    fun again(treeUri: Uri) {
        workManager.enqueueUniqueWork(
            "index_$treeUri",
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            IndexWorker.buildRequest(treeUri),
        )
    }
}

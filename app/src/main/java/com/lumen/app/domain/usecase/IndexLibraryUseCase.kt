package com.lumen.app.domain.usecase

import android.net.Uri
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import com.lumen.app.data.repository.LibraryRepository
import com.lumen.app.worker.IndexWorker
import kotlinx.coroutines.flow.first
import javax.inject.Inject

class IndexLibraryUseCase @Inject constructor(
    private val libraryRepository: LibraryRepository,
    private val workManager: WorkManager,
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
            workManager.enqueueUniqueWork(name, policy, redo.firstOrNull() ?: IndexWorker.buildRequest(uri))
            redo.drop(1).forEach { workManager.enqueueUniqueWork(name, ExistingWorkPolicy.APPEND_OR_REPLACE, it) }
        }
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

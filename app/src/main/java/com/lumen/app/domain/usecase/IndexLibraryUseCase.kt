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
    suspend operator fun invoke() {
        libraryRepository.dropRemovedFolders()
        libraryRepository.folders.first().forEach { uri ->
            workManager.enqueueUniqueWork(
                "index_$uri",
                ExistingWorkPolicy.KEEP,
                IndexWorker.buildRequest(uri),
            )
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

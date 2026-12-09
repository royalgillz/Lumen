package com.lumen.app.domain.usecase

import android.net.Uri
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import com.lumen.app.data.repository.LibraryRepository
import com.lumen.app.worker.IndexWorker
import javax.inject.Inject

class RemoveFolderUseCase @Inject constructor(
    private val libraryRepository: LibraryRepository,
    private val workManager: WorkManager,
) {
    suspend operator fun invoke(treeUri: Uri) {
        workManager.cancelUniqueWork("index_$treeUri")
        libraryRepository.removeFolder(treeUri)
        // Its files now belong to the folder around it, if there is one. After a running
        // pass, which has already decided to leave them out.
        // @spec LIB-DUP-003
        libraryRepository.closestFolderAround(treeUri)?.let { parent ->
            workManager.enqueueUniqueWork(
                "index_$parent",
                ExistingWorkPolicy.APPEND_OR_REPLACE,
                IndexWorker.buildRequest(parent),
            )
        }
    }
}

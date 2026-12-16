package com.lumen.app.domain.usecase

import android.net.Uri
import androidx.work.ExistingWorkPolicy
import androidx.work.WorkManager
import com.lumen.app.data.repository.LibraryRepository
import com.lumen.app.worker.IndexWorker
import kotlinx.coroutines.flow.first
import javax.inject.Inject

class AddFolderUseCase @Inject constructor(
    private val libraryRepository: LibraryRepository,
    private val workManager: WorkManager,
    private val indexLibrary: IndexLibraryUseCase,
) {
    /** Adds the folder and starts reading it. When a library folder already contains it,
     *  nothing is added and that folder is returned. */
    // @spec LIB-DUP-001
    suspend operator fun invoke(treeUri: Uri): Uri? {
        if (treeUri !in libraryRepository.folders.first()) {
            libraryRepository.closestFolderAround(treeUri)?.let { return it }
        }
        // Whoever asks for reading wants it to go on.
        // @spec LIB-IDX-026
        indexLibrary.resume()
        libraryRepository.addFolder(treeUri)
        workManager.enqueueUniqueWork(
            "index_$treeUri",
            ExistingWorkPolicy.REPLACE,
            IndexWorker.buildRequest(treeUri),
        )
        return null
    }
}

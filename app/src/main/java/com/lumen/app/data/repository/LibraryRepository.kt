package com.lumen.app.data.repository

import android.net.Uri
import android.provider.DocumentsContract
import com.lumen.app.data.db.dao.DocumentDao
import com.lumen.app.data.db.entity.DocumentEntity
import com.lumen.app.data.fs.SafRepository
import com.lumen.app.data.fs.libraryTreeCoversDoc
import com.lumen.app.data.fs.libraryTreeCoversTree
import com.lumen.app.domain.model.ExternalOpensGate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class LibraryRepository @Inject constructor(
    private val safRepository: SafRepository,
    private val documentDao: DocumentDao,
) {
    val documents: Flow<List<DocumentEntity>> = documentDao.observeAll()
    val folders: Flow<Set<Uri>> = safRepository.folderUris
    val hasCompletedOnboarding: Flow<Boolean> = safRepository.hasCompletedOnboarding

    // @spec LIB-IDX-026
    val readingPaused: Flow<Boolean> = safRepository.readingPaused.map { it != null }
    suspend fun pauseReading(reindexes: Set<String>) = safRepository.pauseReading(reindexes)
    suspend fun resumeReading(): Set<String>? = safRepository.resumeReading()
    suspend fun setLastAutoRescanAt(ts: Long) = safRepository.setLastAutoRescanAt(ts)
    suspend fun setLastListedAt(ts: Long) = safRepository.setLastListedAt(ts)

    private val accessChecks = MutableStateFlow(0)

    /** Library folders Android no longer lets Lumen read. The folder list does not change
     *  when access does, so [recheckFolderAccess] makes this look again. */
    // flowOn: hasPermissionFor asks the system for its permission list.
    // @spec LIB-CNT-007
    val lostPermissionFolders: Flow<Set<Uri>> = combine(folders, accessChecks) { uris, _ ->
        uris.filter { !hasPermissionFor(it) }.toSet()
    }.flowOn(Dispatchers.IO)

    fun recheckFolderAccess() = accessChecks.update { it + 1 }

    suspend fun addFolder(treeUri: Uri) {
        safRepository.addFolder(treeUri)
        recheckFolderAccess()
        adoptUserData()
    }

    /** What the user attached to files of a folder that was removed goes to the library
     *  folder that lists the same files now. */
    // @spec LIB-DUP-004
    private suspend fun adoptUserData() {
        val current = folders.first()
        val readable = current.filter { hasPermissionFor(it) }
        val positions = safRepository.lastPages.first().keys.map { Uri.decode(it) }
        (documentDao.userDataUris() + positions).distinct()
            // Files opened from other apps have no folder in their URI and keep their own data.
            .filter { uri -> Uri.parse(uri).pathSegments.firstOrNull() == "tree" }
            .filter { uri -> current.none { uri.startsWith("$it/document/") } }
            .forEach { uri -> ownerOf(uri, readable)?.let { moveUserData(uri, it) } }
    }

    /** The folder leaves the list first: an index pass that is still stopping checks the
     *  list to learn that what it wrote last is not wanted. */
    // The gate makes a pass wait that starts because the folder was added again at once: it
    // would find the old rows up to date just before they go.
    // @spec LIB-IDX-015, LIB-IDX-024
    suspend fun removeFolder(treeUri: Uri) = ExternalOpensGate.mutex.withLock {
        safRepository.removeFolder(treeUri)
        dropDocuments(treeUri.toString())
    }

    /** Drops what an index pass wrote for a folder that was removed while it ran. */
    // @spec LIB-IDX-015
    suspend fun dropIfRemoved(treeUri: String) {
        if (folders.first().none { it.toString() == treeUri }) dropDocuments(treeUri)
    }

    /** Drops documents whose folder is no longer in the library. */
    // @spec LIB-IDX-015
    suspend fun dropRemovedFolders() = documentDao.distinctTreeUris().forEach { dropIfRemoved(it) }

    private suspend fun dropDocuments(treeUri: String) {
        // A folder around or inside this one lists the same files from now on.
        // @spec LIB-DUP-003
        val readable = folders.first().filter { hasPermissionFor(it) }
        documentDao.idUrisByTreeUri(treeUri).forEach { row ->
            ownerOf(row.uri, readable)?.let { moveUserData(row.uri, it) }
        }
        documentDao.deleteByTreeUri(treeUri)
    }

    /** The closest library folder that contains [treeUri] and that Lumen can read. */
    // @spec LIB-DUP-001
    suspend fun closestFolderAround(treeUri: Uri): Uri? = folders.first()
        .filter { libraryTreeCoversTree(it.toString(), treeUri.toString()) && hasPermissionFor(it) }
        .maxByOrNull { it.toString().length }

    /** Library folders inside [treeUri] that Lumen can read; their files belong to them. */
    // @spec LIB-DUP-002
    suspend fun foldersInside(treeUri: Uri): List<Uri> = folders.first()
        .filter { libraryTreeCoversTree(treeUri.toString(), it.toString()) && hasPermissionFor(it) }

    /**
     * Drops documents of [folderUri] that its scan no longer lists; the FK cascade cleans up
     * their pages. A file that now belongs to one of the [nested] library folders moves there,
     * or hands over what the user attached to it when that folder has it already. A document
     * saved after [listedAt] stays: that scan could not see it.
     * Structurally unable to touch ephemeral documents: idUrisByTreeUri leaves them out,
     * only the TTL purge may delete them.
     */
    // @spec LIB-EXT-003, LIB-DUP-003, LIB-SAVE-002
    suspend fun removeVanishedDocuments(folderUri: Uri, seen: Set<String>, nested: List<Uri>, listedAt: Long) {
        documentDao.idUrisByTreeUri(folderUri.toString()).filter { it.uri !in seen }.forEach { row ->
            ownerOf(row.uri, nested)?.let { moveUserData(row.uri, it) }
            // Unless the row itself became the owner's copy, or was saved after the listing.
            // A time in the future comes from a clock that was wrong.
            val gone = documentDao.getById(row.id)?.let {
                it.uri == row.uri && it.addedAt !in listedAt..System.currentTimeMillis()
            }
            if (gone == true) documentDao.delete(row.id)
        }
    }

    /** The innermost of [trees] that holds the file at [docUri]. */
    private fun ownerOf(docUri: String, trees: List<Uri>): Uri? = trees
        .filter { libraryTreeCoversDoc(it.toString(), docUri) }
        .maxByOrNull { it.toString().length }

    // The place in the document comes from the copy that was opened last.
    private suspend fun moveUserData(oldUri: String, owner: Uri) {
        val newUri = sameFileIn(owner, oldUri)
        val oldOpened = documentDao.getByUri(oldUri)?.lastOpenedAt ?: 0L
        val newOpened = documentDao.getByUri(newUri)?.lastOpenedAt ?: 0L
        if (oldOpened > newOpened || safRepository.getLastPage(newUri) == null) {
            safRepository.mergeLastPage(oldUri, newUri)
        }
        documentDao.moveUserData(oldUri, newUri, owner.toString())
    }

    private fun sameFileIn(treeUri: Uri, docUri: String): String =
        DocumentsContract.buildDocumentUriUsingTree(
            treeUri, DocumentsContract.getDocumentId(Uri.parse(docUri)),
        ).toString()

    fun hasPermissionFor(uri: Uri): Boolean = safRepository.hasPersistedPermission(uri)

    suspend fun requestReindex(id: Long) = documentDao.requestReindex(id)
}

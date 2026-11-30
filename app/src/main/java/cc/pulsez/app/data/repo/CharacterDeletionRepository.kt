package cc.pulsez.app.data.repo

import androidx.room.withTransaction
import cc.pulsez.app.data.attachments.AttachmentStore
import cc.pulsez.app.data.db.DeletedCharacterEntity
import cc.pulsez.app.data.db.PendingAttachmentDeleteEntity
import cc.pulsez.app.data.db.PulsezDatabase
import cc.pulsez.app.script.Fts4ScriptSearchStore
import cc.pulsez.app.script.ScriptSearchStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class CharacterDeletionResult(
    val deletedCount: Int,
    val pendingAttachmentFiles: Int,
)

/** Permanent, role-scoped deletion. Shared group history is retained; late writes are blocked by DB guards. */
class CharacterDeletionRepository(
    private val db: PulsezDatabase,
    private val onCharactersDeleted: (suspend (List<String>) -> Unit)? = null,
    private val searchStore: ScriptSearchStore = Fts4ScriptSearchStore(db),
    private val deleteFile: suspend (AttachmentStore, String) -> Unit = { store, path ->
        withContext(Dispatchers.IO) { store.delete(path) }
        Unit
    },
) {
    suspend fun deleteCharacters(
        characterIds: Collection<String>,
        store: AttachmentStore,
        at: Long = System.currentTimeMillis(),
    ): CharacterDeletionResult {
        val ids = characterIds.asSequence().filter(String::isNotBlank).distinct().toList()
        if (ids.isEmpty()) return CharacterDeletionResult(0, 0)

        val prepared = db.withTransaction {
            val liveChars = ids.mapNotNull { db.characterDao().byId(it) }
            val liveIds = liveChars.map { it.id }
            if (liveIds.isEmpty()) return@withTransaction PreparedDeletion(emptyList(), emptyList())

            liveIds.forEach { id -> db.deletedCharacterDao().tombstone(DeletedCharacterEntity(id, at)) }

            val attachments = liveIds.flatMap { id -> db.attachmentDao().forCharacterSingleChats(id) }
                .distinctBy { it.id }
            val attachmentCleanupRows = attachments.map { attachment ->
                PendingAttachmentDeleteEntity(
                    attachmentId = attachment.id,
                    localPath = attachment.localPath,
                    requestedAt = at,
                )
            }
            val knownPaths = attachmentCleanupRows.map { it.localPath }.toMutableSet()
            val avatarCleanupRows = liveChars.mapNotNull { character ->
                val avatarPath = character.avatarUri?.trim()?.takeIf { it.isNotEmpty() && !it.contains("://") }
                    ?: return@mapNotNull null
                if (!knownPaths.add(avatarPath)) return@mapNotNull null
                PendingAttachmentDeleteEntity(
                    attachmentId = "avatar_${character.id}",
                    localPath = avatarPath,
                    requestedAt = at,
                )
            }
            val allCleanupRows = attachmentCleanupRows + avatarCleanupRows
            if (allCleanupRows.isNotEmpty()) {
                db.pendingAttachmentDeleteDao().upsertAll(allCleanupRows)
            }
            if (attachmentCleanupRows.isNotEmpty()) {
                db.attachmentDao().deleteByIds(attachmentCleanupRows.map { it.attachmentId })
            }

            for (characterId in liveIds) {
                val roleThreads = db.threadDao().singleThreadIdsForCharacter(characterId)
                val groups = db.importBatchDao().groupsForCharacter(characterId)
                groups.forEach { group ->
                    db.importBatchDao().deleteWindowsForGroup(group.batchId, group.id)
                }
                db.importBatchDao().deleteSourcesForCharacter(characterId)
                db.importBatchDao().deleteGroupsForCharacter(characterId)

                // Group messages and group thread state stay. Only this role's private memory and membership go.
                db.memoryDao().deleteForCharacterOwner(characterId)
                db.threadMemberDao().removeForCharacter(characterId)

                roleThreads.forEach { threadId ->
                    db.threadStateDao().deleteForThread(threadId)
                    db.memoryDao().deleteForThread(threadId)
                    db.chunkDao().deleteTermsForThread(threadId)
                    db.chunkDao().deleteForThread(threadId)
                    searchStore.deleteByThread(threadId)
                    db.scriptDao().deleteSectionsForThread(threadId)
                    db.scriptDao().deleteDocForThread(threadId)
                    db.messageDao().deleteForThread(threadId)
                    db.segmentDao().deleteForThread(threadId)
                    db.threadDao().deleteById(threadId)
                }
                db.characterDao().deleteById(characterId)
            }
            PreparedDeletion(liveIds, allCleanupRows.map { it.attachmentId })
        }

        val unresolved = retryPendingAttachmentFiles(store, prepared.attachmentIds.toSet())
        if (prepared.characterIds.isNotEmpty()) {
            try {
                onCharactersDeleted?.invoke(prepared.characterIds)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // Best-effort cleanup of auxiliary awakening cache.
            }
        }
        return CharacterDeletionResult(prepared.characterIds.size, unresolved)
    }

    /** Retry all previously recorded file removals. Called at startup and after a deletion attempt. */
    suspend fun retryPendingAttachmentFiles(store: AttachmentStore): Int =
        retryPendingAttachmentFiles(store, onlyIds = null)

    private suspend fun retryPendingAttachmentFiles(
        store: AttachmentStore,
        onlyIds: Set<String>?,
    ): Int {
        val rows = db.pendingAttachmentDeleteDao().all().filter { onlyIds == null || it.attachmentId in onlyIds }
        for (row in rows) {
            try {
                deleteFile(store, row.localPath)
                db.pendingAttachmentDeleteDao().delete(row.attachmentId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                db.pendingAttachmentDeleteDao().recordAttempt(row.attachmentId, System.currentTimeMillis())
            }
        }
        return db.pendingAttachmentDeleteDao().all().count { onlyIds == null || it.attachmentId in onlyIds }
    }

    private data class PreparedDeletion(
        val characterIds: List<String>,
        val attachmentIds: List<String>,
    )
}

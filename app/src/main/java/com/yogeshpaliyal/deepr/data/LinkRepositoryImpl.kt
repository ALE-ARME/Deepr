package com.yogeshpaliyal.deepr.data

import android.content.Context
import app.cash.sqldelight.Query
import com.yogeshpaliyal.deepr.DeeprQueries
import com.yogeshpaliyal.deepr.GetAllTagsWithCount
import com.yogeshpaliyal.deepr.GetLinksAndTags
import com.yogeshpaliyal.deepr.Profile
import com.yogeshpaliyal.deepr.Tags
import com.yogeshpaliyal.deepr.backup.AutoBackupWorker
import com.yogeshpaliyal.deepr.backup.GoogleDriveAutoBackupWorker
import com.yogeshpaliyal.deepr.caldav.CalDavSyncManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class LinkRepositoryImpl(
    private val context: Context,
    private val deeprQueries: DeeprQueries,
    private val calDavSyncManager: CalDavSyncManager? = null,
) : LinkRepository {
    /**
     * Schedules auto backup after data modification.
     */
    private fun scheduleAutoBackup() {
        GoogleDriveAutoBackupWorker.scheduleBackup(context)
        AutoBackupWorker.scheduleBackup(context)
        calDavSyncManager?.onLocalDataChanged()
    }

    // Profile operations
    override suspend fun insertProfile(
        name: String,
        priority: Long?,
        isPrivate: Long,
    ) {
        withContext(Dispatchers.IO) {
            if (priority != null) {
                deeprQueries.insertProfileWithPriority(name, priority, isPrivate)
            } else {
                deeprQueries.insertProfileAutoPriority(name, isPrivate)
            }
        }
        scheduleAutoBackup()
    }

    override fun getAllProfiles(): Query<Profile> = deeprQueries.getAllProfiles()

    override suspend fun getProfileById(id: Long): Profile? =
        withContext(Dispatchers.IO) {
            deeprQueries.getProfileById(id).executeAsOneOrNull()
        }

    override suspend fun getProfileByName(
        name: String,
        isPrivate: Long,
    ): Profile? =
        withContext(Dispatchers.IO) {
            deeprQueries.getProfileByName(name, isPrivate).executeAsOneOrNull()
        }

    override suspend fun updateProfile(
        name: String,
        themeMode: String,
        colorTheme: String,
        id: Long,
    ) {
        withContext(Dispatchers.IO) {
            deeprQueries.updateProfile(name, themeMode, colorTheme, id)
        }
        scheduleAutoBackup()
    }

    override suspend fun updateProfileArchived(
        isArchived: Long,
        id: Long,
    ) {
        withContext(Dispatchers.IO) {
            deeprQueries.updateProfileArchived(isArchived, id)
        }
        scheduleAutoBackup()
    }

    override suspend fun updateProfilePriority(
        id: Long,
        priority: Long,
    ) {
        withContext(Dispatchers.IO) {
            deeprQueries.updateProfilePriority(
                priority,
                id,
            )
        }
        scheduleAutoBackup()
    }

    override suspend fun updateProfilesPriority(profilePriorities: List<ProfilePriorityUpdate>) {
        withContext(Dispatchers.IO) {
            deeprQueries.transaction {
                profilePriorities.forEach { update ->
                    deeprQueries.updateProfilePriority(update.priority, update.profileId)
                }
            }
        }
        scheduleAutoBackup()
    }

    suspend fun getMaxPriority(): Long =
        withContext(Dispatchers.IO) {
            deeprQueries.maxPriority().executeAsOneOrNull()?.MAX ?: 0L
        }

    override suspend fun deleteProfile(id: Long) {
        withContext(Dispatchers.IO) {
            deeprQueries.transaction {
                // Links are removed by the ON DELETE CASCADE of Deepr.profileId,
                // while the tags bound to this profile have no such constraint.
                deeprQueries.deleteTagsForProfile(id)
                deeprQueries.deleteProfile(id)
            }
        }
        scheduleAutoBackup()
    }

    override fun countProfiles(): Query<Long> = deeprQueries.countProfiles()

    // Tag operations
    override fun getAllTags(
        isPrivate: Long,
        profileId: Long,
    ): Query<Tags> = deeprQueries.getAllTags(isPrivate, profileId)

    override fun getAllTagsWithCount(isPrivate: Long): Query<GetAllTagsWithCount> = deeprQueries.getAllTagsWithCount(isPrivate)

    override suspend fun getTagByName(
        tagName: String,
        isPrivate: Long,
    ): Tags? =
        withContext(Dispatchers.IO) {
            deeprQueries.getTagByName(tagName, isPrivate).executeAsOneOrNull()
        }

    override suspend fun insertTag(
        tagName: String,
        isPrivate: Long,
        isGlobal: Boolean,
        profileIds: List<Long>,
    ) {
        withContext(Dispatchers.IO) {
            deeprQueries.transaction {
                deeprQueries.insertTag(tagName, isPrivate, if (isGlobal) 1L else 0L)
                if (!isGlobal && profileIds.isNotEmpty()) {
                    val tag = deeprQueries.getTagByName(tagName, isPrivate).executeAsOneOrNull()
                    if (tag != null) {
                        profileIds.forEach { profileId ->
                            deeprQueries.insertTagProfile(tag.id, profileId)
                        }
                    }
                }
            }
        }
        scheduleAutoBackup()
    }

    override suspend fun insertTag(
        tagName: String,
        isPrivate: Long,
        profileId: Long,
    ) {
        insertTag(
            tagName = tagName,
            isPrivate = isPrivate,
            isGlobal = profileId == com.yogeshpaliyal.deepr.util.GLOBAL_TAG_PROFILE_ID,
            profileIds =
                if (profileId != com.yogeshpaliyal.deepr.util.GLOBAL_TAG_PROFILE_ID) {
                    listOf(profileId)
                } else {
                    emptyList()
                },
        )
    }

    override suspend fun updateTag(
        id: Long,
        name: String,
        isGlobal: Boolean,
        profileIds: List<Long>,
    ) {
        withContext(Dispatchers.IO) {
            deeprQueries.transaction {
                deeprQueries.updateTag(name, if (isGlobal) 1L else 0L, id)
                deeprQueries.deleteTagProfiles(id)
                if (!isGlobal) {
                    profileIds.forEach { profileId ->
                        deeprQueries.insertTagProfile(id, profileId)
                    }
                }
            }
        }
        scheduleAutoBackup()
    }

    override suspend fun updateTag(
        name: String,
        profileId: Long,
        id: Long,
    ) {
        updateTag(
            id = id,
            name = name,
            isGlobal = profileId == com.yogeshpaliyal.deepr.util.GLOBAL_TAG_PROFILE_ID,
            profileIds =
                if (profileId != com.yogeshpaliyal.deepr.util.GLOBAL_TAG_PROFILE_ID) {
                    listOf(profileId)
                } else {
                    emptyList()
                },
        )
    }

    override suspend fun deleteTag(id: Long) {
        withContext(Dispatchers.IO) {
            deeprQueries.deleteTag(id)
        }
        scheduleAutoBackup()
    }

    override suspend fun deleteTagRelations(id: Long) {
        withContext(Dispatchers.IO) {
            deeprQueries.deleteTagRelations(id)
        }
        scheduleAutoBackup()
    }

    override suspend fun deleteTagsForProfile(profileId: Long) {
        withContext(Dispatchers.IO) {
            deeprQueries.deleteTagsForProfile(profileId)
        }
        scheduleAutoBackup()
    }

    override suspend fun getProfilesForTag(tagId: Long): List<Long> =
        withContext(Dispatchers.IO) {
            deeprQueries.getProfilesForTag(tagId).executeAsList()
        }

    override fun getAllTagProfiles(): Query<com.yogeshpaliyal.deepr.TagProfiles> = deeprQueries.getAllTagProfiles()

    // Link-Tag operations
    override suspend fun addTagToLink(
        linkId: Long,
        tagId: Long,
    ) {
        withContext(Dispatchers.IO) {
            deeprQueries.addTagToLink(linkId, tagId)
        }
        scheduleAutoBackup()
    }

    override suspend fun removeTagFromLink(
        linkId: Long,
        tagId: Long,
    ) {
        withContext(Dispatchers.IO) {
            deeprQueries.removeTagFromLink(linkId, tagId)
        }
        scheduleAutoBackup()
    }

    override suspend fun getTagsForLink(linkId: Long): List<Tags> =
        withContext(Dispatchers.IO) {
            deeprQueries.getTagsForLink(linkId).executeAsList()
        }

    override suspend fun hasTagLinks(tagId: Long): Long =
        withContext(Dispatchers.IO) {
            deeprQueries.hasTagLinks(tagId).executeAsOne()
        }

    override suspend fun deleteLinkRelations(linkId: Long) {
        withContext(Dispatchers.IO) {
            deeprQueries.deleteLinkRelations(linkId)
        }
        scheduleAutoBackup()
    }

    // Link operations
    override fun getLinksAndTags(
        globalSearch: Long,
        profileId: Long,
        searchQuery1: String,
        searchQuery2: String,
        searchQuery3: String,
        searchQuery4: String,
        favouriteFilter1: Long,
        favouriteFilter2: Long,
        tagIdsString1: String,
        tagIdsString2: String,
        sortType1: String,
        sortField1: String,
        sortType2: String,
        sortField2: String,
    ): Query<GetLinksAndTags> =
        deeprQueries.getLinksAndTags(
            globalSearch,
            profileId,
            searchQuery1,
            searchQuery2,
            searchQuery3,
            searchQuery4,
            favouriteFilter1,
            favouriteFilter2,
            tagIdsString1,
            tagIdsString2,
            sortType1,
            sortField1,
            sortType2,
            sortField2,
        )

    override fun countOfLinks(profileId: Long): Query<Long> = deeprQueries.countOfLinks(profileId)

    override fun countOfFavouriteLinks(profileId: Long): Query<Long> = deeprQueries.countOfFavouriteLinks(profileId)

    override suspend fun insertDeepr(
        link: String,
        name: String,
        openedCount: Long,
        notes: String,
        thumbnail: String,
        isFavourite: Long,
        profileId: Long,
        targetApp: String,
    ) {
        withContext(Dispatchers.IO) {
            deeprQueries.insertDeepr(link, name, openedCount, notes, thumbnail, isFavourite, profileId, targetApp)
        }
        scheduleAutoBackup()
    }

    override suspend fun lastInsertRowId(): Long? =
        withContext(Dispatchers.IO) {
            deeprQueries.lastInsertRowId().executeAsOneOrNull()
        }

    override suspend fun updateDeeplink(
        newLink: String,
        newName: String,
        notes: String,
        thumbnail: String,
        isFavourite: Long,
        profileId: Long,
        targetApp: String,
        id: Long,
    ) {
        withContext(Dispatchers.IO) {
            deeprQueries.updateDeeplink(newLink, newName, notes, thumbnail, isFavourite, profileId, targetApp, id)
        }
        scheduleAutoBackup()
    }

    override suspend fun deleteDeeprById(id: Long) {
        withContext(Dispatchers.IO) {
            deeprQueries.deleteDeeprById(id)
        }
        scheduleAutoBackup()
    }

    override suspend fun incrementOpenedCount(id: Long) {
        withContext(Dispatchers.IO) {
            deeprQueries.incrementOpenedCount(id)
        }
    }

    override suspend fun resetOpenedCount(id: Long) {
        withContext(Dispatchers.IO) {
            deeprQueries.resetOpenedCount(id)
        }
    }

    override suspend fun toggleFavourite(id: Long) {
        withContext(Dispatchers.IO) {
            deeprQueries.toggleFavourite(id)
        }
        scheduleAutoBackup()
    }

    override suspend fun insertDeeprOpenLog(id: Long) {
        withContext(Dispatchers.IO) {
            deeprQueries.insertDeeprOpenLog(id)
        }
    }
}

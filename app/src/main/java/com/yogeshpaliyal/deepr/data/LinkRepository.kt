package com.yogeshpaliyal.deepr.data

import app.cash.sqldelight.Query
import com.yogeshpaliyal.deepr.GetAllTagsWithCount
import com.yogeshpaliyal.deepr.GetLinksAndTags
import com.yogeshpaliyal.deepr.Profile
import com.yogeshpaliyal.deepr.Tags

data class ProfilePriorityUpdate(
    val profileId: Long,
    val priority: Long,
)

interface LinkRepository {
    // Profile operations

    /**
     * Inserts a new profile.
     * @param name The name of the profile.
     * @param priority The priority. If null, calculates the next available priority.
     */
    suspend fun insertProfile(
        name: String,
        priority: Long? = null,
        isPrivate: Long = 0L,
    )

    fun getAllProfiles(): Query<Profile>

    suspend fun getProfileById(id: Long): Profile?

    suspend fun getProfileByName(
        name: String,
        isPrivate: Long = 0L,
    ): Profile?

    suspend fun updateProfile(
        name: String,
        themeMode: String,
        colorTheme: String,
        id: Long,
    )

    suspend fun updateProfileArchived(
        isArchived: Long,
        id: Long,
    )

    /**
     * Updates the priority of a given profile.
     * @param id The profile ID
     * @param priority The new priority to set
     */
    suspend fun updateProfilePriority(
        id: Long,
        priority: Long,
    )

    suspend fun updateProfilesPriority(profilePriorities: List<ProfilePriorityUpdate>)

    suspend fun deleteProfile(id: Long)

    fun countProfiles(): Query<Long>

    // Tag operations

    /**
     * Returns the global tags plus the ones bound to the given profile.
     */
    fun getAllTags(
        isPrivate: Long,
        profileId: Long,
    ): Query<Tags>

    /**
     * Returns all tags with the count of links using each of them.
     */
    fun getAllTagsWithCount(isPrivate: Long): Query<GetAllTagsWithCount>

    suspend fun getTagByName(
        tagName: String,
        isPrivate: Long,
    ): Tags?

    suspend fun getTagByName(
        tagName: String,
        isPrivate: Long,
        profileId: Long,
    ): Tags? = getTagByName(tagName, isPrivate)

    suspend fun insertTag(
        tagName: String,
        isPrivate: Long,
        isGlobal: Boolean = true,
        profileIds: List<Long> = emptyList(),
    )

    suspend fun insertTag(
        tagName: String,
        isPrivate: Long,
        profileId: Long,
    )

    suspend fun updateTag(
        id: Long,
        name: String,
        isGlobal: Boolean,
        profileIds: List<Long>,
    )

    suspend fun updateTag(
        name: String,
        profileId: Long,
        id: Long,
    )

    suspend fun deleteTag(id: Long)

    suspend fun deleteTagRelations(id: Long)

    /**
     * Deletes every tag bound to the given profile that is not global and has no
     * other profile associations.
     */
    suspend fun deleteTagsForProfile(profileId: Long)

    suspend fun getProfilesForTag(tagId: Long): List<Long>

    fun getAllTagProfiles(): Query<com.yogeshpaliyal.deepr.TagProfiles>

    // Link-Tag operations
    suspend fun addTagToLink(
        linkId: Long,
        tagId: Long,
    )

    suspend fun removeTagFromLink(
        linkId: Long,
        tagId: Long,
    )

    suspend fun getTagsForLink(linkId: Long): List<Tags>

    suspend fun hasTagLinks(tagId: Long): Long

    suspend fun deleteLinkRelations(linkId: Long)

    // Link operations
    fun getLinksAndTags(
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
    ): Query<GetLinksAndTags>

    fun countOfLinks(profileId: Long): Query<Long>

    fun countOfFavouriteLinks(profileId: Long): Query<Long>

    suspend fun insertDeepr(
        link: String,
        name: String,
        openedCount: Long,
        notes: String,
        thumbnail: String,
        isFavourite: Long,
        profileId: Long,
        targetApp: String = "",
    )

    suspend fun lastInsertRowId(): Long?

    suspend fun updateDeeplink(
        newLink: String,
        newName: String,
        notes: String,
        thumbnail: String,
        isFavourite: Long,
        profileId: Long,
        targetApp: String = "",
        id: Long,
    )

    suspend fun deleteDeeprById(id: Long)

    suspend fun incrementOpenedCount(id: Long)

    suspend fun resetOpenedCount(id: Long)

    suspend fun toggleFavourite(id: Long)

    suspend fun insertDeeprOpenLog(id: Long)
}

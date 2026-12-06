package com.yogeshpaliyal.deepr.backup.importer

import android.content.Context
import android.net.Uri
import com.opencsv.CSVParserBuilder
import com.opencsv.CSVReaderBuilder
import com.opencsv.exceptions.CsvException
import com.yogeshpaliyal.deepr.DeeprQueries
import com.yogeshpaliyal.deepr.backup.ImportResult
import com.yogeshpaliyal.deepr.backup.SafPermissionHelper
import com.yogeshpaliyal.deepr.preference.AppPreferenceDataStore
import com.yogeshpaliyal.deepr.util.Constants
import com.yogeshpaliyal.deepr.util.RequestResult
import kotlinx.coroutines.flow.first
import java.io.IOException

/**
 * Importer for CSV files containing bookmark data.
 */
class CsvBookmarkImporter(
    private val context: Context,
    private val deeprQueries: DeeprQueries,
    private val appPreferenceDataStore: AppPreferenceDataStore,
) : BookmarkImporter {
    override suspend fun import(uri: Uri): RequestResult<ImportResult> {
        var updatedCount = 0
        var skippedCount = 0
        val settingsMap = mutableMapOf<String, String>()

        try {
            val defaultProfileId = appPreferenceDataStore.getSelectedProfileId.first()
            context.contentResolver.openInputStream(uri)?.use { inputStream ->

                inputStream.reader().use { reader ->
                    val customParser =
                        CSVParserBuilder()
                            .build()
                    val csvReader =
                        CSVReaderBuilder(reader)
                            .withCSVParser(customParser)
                            .build()

                    val allRows = csvReader.readAll()
                    var currentSection = ""

                    deeprQueries.transaction {
                        allRows.forEach { row ->
                            if (row.size >= 2 && row[0] == "SECTION") {
                                currentSection = row[1]
                                return@forEach
                            }

                            when (currentSection) {
                                "PROFILES" -> {
                                    if (row.size >= 2 && row[0] != "ProfileName") {
                                        val profileName = row[0]
                                        val priority = row[1].toLongOrNull() ?: 0L
                                        val themeMode = row.getOrNull(2) ?: "system"
                                        val colorTheme = row.getOrNull(3) ?: "dynamic"
                                        val isArchived = row.getOrNull(4)?.toLongOrNull()

                                        val existing = deeprQueries.getProfileByName(profileName, 0L).executeAsOneOrNull()
                                        if (existing == null) {
                                            deeprQueries.insertProfileWithPriority(profileName, priority, 0L)
                                            val profileId = deeprQueries.lastInsertRowId().executeAsOne()
                                            deeprQueries.updateProfile(profileName, themeMode, colorTheme, profileId)
                                            if (isArchived != null) {
                                                deeprQueries.updateProfileArchived(isArchived, profileId)
                                            }
                                        } else {
                                            // Update existing profile settings and priority
                                            deeprQueries.updateProfile(profileName, themeMode, colorTheme, existing.id)
                                            deeprQueries.updateProfilePriority(priority, existing.id)
                                            if (isArchived != null) {
                                                deeprQueries.updateProfileArchived(isArchived, existing.id)
                                            }
                                        }
                                    }
                                }

                                "LINKS" -> {
                                    if (row.size >= 4 && row[0].isBlank() && row[1] == Constants.Settings.MARKER) {
                                        val key = row[2]
                                        val value = row[3]
                                        if (key.isNotBlank()) {
                                            settingsMap[key] = value
                                        }
                                    } else if (row.size >= 3 && row[0] != Constants.Header.LINK) {
                                        val link = row[0]
                                        val createdAt = row[1]
                                        val openedCount = row[2].toLongOrNull() ?: 0L
                                        val name = row.getOrNull(3) ?: ""
                                        val notes = row.getOrNull(4) ?: ""
                                        val tagsString = row.getOrNull(5) ?: ""
                                        val thumbnail = row.getOrNull(6) ?: ""
                                        val isFavourite = row.getOrNull(7)?.toLongOrNull() ?: 0
                                        val profileName = row.getOrNull(8)?.trim()?.takeIf { it.isNotBlank() }

                                        val existing = deeprQueries.getDeeprByLink(link).executeAsOneOrNull()
                                        if (link.isNotBlank() && existing == null) {
                                            updatedCount++
                                            val profileID =
                                                profileName?.let {
                                                    val profile = deeprQueries.getProfileByName(it, 0L).executeAsOneOrNull()
                                                    if (profile == null) {
                                                        deeprQueries.insertProfileAutoPriority(it, 0L)
                                                        deeprQueries.lastInsertRowId().executeAsOneOrNull()
                                                    } else {
                                                        profile.id
                                                    }
                                                } ?: defaultProfileId
                                            deeprQueries.importDeepr(
                                                link = link,
                                                openedCount = openedCount,
                                                name = name,
                                                notes = notes,
                                                thumbnail = thumbnail,
                                                isFavourite = isFavourite,
                                                createdAt = createdAt,
                                                profileId = profileID,
                                                targetApp = "",
                                            )
                                            val linkId = deeprQueries.lastInsertRowId().executeAsOne()

                                            // Import tags if present
                                            if (tagsString.isNotBlank()) {
                                                val tagNames =
                                                    tagsString
                                                        .split(",")
                                                        .map { it.trim() }
                                                        .filter { it.isNotEmpty() }
                                                tagNames.forEach { tagName ->
                                                    deeprQueries.insertTag(tagName, 0L, 1L)
                                                    // Get tag ID and link it
                                                    val tag =
                                                        deeprQueries
                                                            .getTagByName(tagName, 0L)
                                                            .executeAsOneOrNull()
                                                    if (tag != null) {
                                                        deeprQueries.addTagToLink(linkId, tag.id)
                                                    }
                                                }
                                            }
                                        } else if (link.isNotBlank()) {
                                            skippedCount++
                                        }
                                    }
                                }

                                "SETTINGS" -> {
                                    if (row.size >= 2 && row[0] != "SettingKey") {
                                        val key = row[0]
                                        val value = row[1]
                                        if (key.isNotBlank()) {
                                            settingsMap[key] = value
                                        }
                                    }
                                }

                                // Fallback for old format (without SECTION)
                                "" -> {
                                    if (row.size >= 4 && row[0].isBlank() && row[1] == Constants.Settings.MARKER) {
                                        val key = row[2]
                                        val value = row[3]
                                        if (key.isNotBlank()) {
                                            settingsMap[key] = value
                                        }
                                    } else if (row.size >= 3 && row[0] != Constants.Header.LINK) {
                                        val link = row[0]
                                        val createdAt = row[1]
                                        val openedCount = row[2].toLongOrNull() ?: 0L
                                        val name = row.getOrNull(3) ?: ""
                                        val notes = row.getOrNull(4) ?: ""
                                        val tagsString = row.getOrNull(5) ?: ""
                                        val thumbnail = row.getOrNull(6) ?: ""
                                        val isFavourite = row.getOrNull(7)?.toLongOrNull() ?: 0
                                        val profileName = row.getOrNull(8)?.trim()?.takeIf { it.isNotBlank() }
                                        val profilePriority = row.getOrNull(9)?.toLongOrNull()

                                        val existing = deeprQueries.getDeeprByLink(link).executeAsOneOrNull()
                                        if (link.isNotBlank() && existing == null) {
                                            updatedCount++
                                            val profileID =
                                                profileName?.let {
                                                    val profile = deeprQueries.getProfileByName(it, 0L).executeAsOneOrNull()
                                                    if (profile == null) {
                                                        if (profilePriority != null) {
                                                            deeprQueries.insertProfileWithPriority(it, profilePriority, 0L)
                                                        } else {
                                                            deeprQueries.insertProfileAutoPriority(it, 0L)
                                                        }
                                                        deeprQueries.lastInsertRowId().executeAsOneOrNull()
                                                    } else {
                                                        profile.id
                                                    }
                                                } ?: defaultProfileId
                                            deeprQueries.importDeepr(
                                                link = link,
                                                openedCount = openedCount,
                                                name = name,
                                                notes = notes,
                                                thumbnail = thumbnail,
                                                isFavourite = isFavourite,
                                                createdAt = createdAt,
                                                profileId = profileID,
                                                targetApp = "",
                                            )
                                            val linkId = deeprQueries.lastInsertRowId().executeAsOne()

                                            // Import tags if present
                                            if (tagsString.isNotBlank()) {
                                                val tagNames =
                                                    tagsString
                                                        .split(",")
                                                        .map { it.trim() }
                                                        .filter { it.isNotEmpty() }
                                                tagNames.forEach { tagName ->
                                                    deeprQueries.insertTag(tagName, 0L, 1L)
                                                    val tag =
                                                        deeprQueries
                                                            .getTagByName(tagName, 0L)
                                                            .executeAsOneOrNull()
                                                    if (tag != null) {
                                                        deeprQueries.addTagToLink(linkId, tag.id)
                                                    }
                                                }
                                            }
                                        } else if (link.isNotBlank()) {
                                            skippedCount++
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            applySettings(settingsMap)

            return RequestResult.Success(ImportResult(updatedCount, skippedCount))
        } catch (e: IOException) {
            return RequestResult.Error("Error reading file: ${e.message}")
        } catch (e: CsvException) {
            return RequestResult.Error("Error parsing CSV file: ${e.message}")
        } catch (e: Exception) {
            return RequestResult.Error("An unexpected error occurred: ${e.message}")
        }
    }

    private suspend fun applySettings(settings: Map<String, String>) {
        settings[Constants.Settings.SORTING_ORDER]?.let {
            appPreferenceDataStore.setSortingOrder(it)
        }
        settings[Constants.Settings.VIEW_TYPE]?.toIntOrNull()?.let {
            appPreferenceDataStore.setViewType(it)
        }
        settings[Constants.Settings.USE_LINK_BASED_ICONS]?.toBooleanStrictOrNull()?.let {
            appPreferenceDataStore.setUseLinkBasedIcons(it)
        }
        settings[Constants.Settings.DEFAULT_PAGE_FAVOURITES]?.toBooleanStrictOrNull()?.let {
            appPreferenceDataStore.setDefaultPageFavourites(it)
        }
        settings[Constants.Settings.IS_THUMBNAIL_ENABLE]?.toBooleanStrictOrNull()?.let {
            appPreferenceDataStore.setThumbnailEnable(it)
        }
        settings[Constants.Settings.THEME_MODE]?.let {
            appPreferenceDataStore.setThemeMode(it)
        }
        settings[Constants.Settings.SHOW_NOTES_INSTEAD_OF_COUNTER]?.toBooleanStrictOrNull()?.let {
            appPreferenceDataStore.setShowNotesInsteadOfCounter(it)
        }
        // Legacy showOpenCounter mapping
        settings["showOpenCounter"]?.toBooleanStrictOrNull()?.let { showOpenCounter ->
            appPreferenceDataStore.setShowNotesInsteadOfCounter(!showOpenCounter)
        }
        settings[Constants.Settings.CLIPBOARD_LINK_DETECTION_ENABLED]?.toBooleanStrictOrNull()?.let {
            appPreferenceDataStore.setClipboardLinkDetectionEnabled(it)
        }
        settings[Constants.Settings.HIDE_LINK_URL]?.toBooleanStrictOrNull()?.let {
            appPreferenceDataStore.setHideLinkUrl(it)
        }
        settings[Constants.Settings.HIDE_DATE_OF_CREATION]?.toBooleanStrictOrNull()?.let {
            appPreferenceDataStore.setHideDateOfCreation(it)
        }

        // Apply new settings
        settings[Constants.Settings.LANGUAGE_CODE]?.let {
            appPreferenceDataStore.setLanguageCode(it)
        }
        settings[Constants.Settings.AUTO_BACKUP_INTERVAL]?.toLongOrNull()?.let {
            appPreferenceDataStore.setAutoBackupInterval(it)
        }
        val importedBackupLocation = settings[Constants.Settings.AUTO_BACKUP_LOCATION].orEmpty()
        if (importedBackupLocation.isNotEmpty() &&
            SafPermissionHelper.hasPersistedWritePermission(context, importedBackupLocation)
        ) {
            appPreferenceDataStore.setAutoBackupLocation(importedBackupLocation)
            settings[Constants.Settings.AUTO_BACKUP_ENABLED]?.toBooleanStrictOrNull()?.let {
                appPreferenceDataStore.setAutoBackupEnabled(it)
            }
        }
        val importedSyncPath = settings[Constants.Settings.SYNC_FILE_PATH].orEmpty()
        if (importedSyncPath.isNotEmpty() &&
            SafPermissionHelper.hasPersistedWritePermission(context, importedSyncPath)
        ) {
            appPreferenceDataStore.setSyncFilePath(importedSyncPath)
            settings[Constants.Settings.SYNC_ENABLED]?.toBooleanStrictOrNull()?.let {
                appPreferenceDataStore.setSyncEnabled(it)
            }
        }
        settings[Constants.Settings.SERVER_PORT]?.let {
            appPreferenceDataStore.setServerPort(it)
        }
        settings[Constants.Settings.SERVER_INACTIVITY_TIMEOUT]?.toIntOrNull()?.let {
            appPreferenceDataStore.setServerInactivityTimeoutMinutes(it)
        }
        settings[Constants.Settings.SERVER_PASSWORD]?.let {
            appPreferenceDataStore.setServerPassword(it)
        }
        settings[Constants.Settings.DEFAULT_PROFILE_NAME]?.let { name ->
            val profile = deeprQueries.getProfileByName(name, 0L).executeAsOneOrNull()
            if (profile != null) {
                appPreferenceDataStore.setDefaultProfileId(profile.id)
            }
        }
        settings[Constants.Settings.SILENT_SAVE_PROFILE_NAME]?.let { name ->
            val profile = deeprQueries.getProfileByName(name, 0L).executeAsOneOrNull()
            if (profile != null) {
                appPreferenceDataStore.setSilentSaveProfileId(profile.id)
            }
        }
    }

    override fun getDisplayName(): String = "CSV"

    override fun getSupportedMimeTypes(): Array<String> =
        arrayOf(
            "text/csv",
            "text/comma-separated-values",
            "application/csv",
        )
}

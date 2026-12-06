package com.yogeshpaliyal.deepr.sync

import android.content.Context
import androidx.core.net.toUri
import com.yogeshpaliyal.deepr.DeeprQueries
import com.yogeshpaliyal.deepr.ListDeeprWithTagsAsc
import com.yogeshpaliyal.deepr.R
import com.yogeshpaliyal.deepr.backup.SafPermissionHelper
import com.yogeshpaliyal.deepr.preference.AppPreferenceDataStore
import com.yogeshpaliyal.deepr.util.RequestResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SyncRepositoryImpl(
    private val context: Context,
    private val deeprQueries: DeeprQueries,
    private val preferenceDataStore: AppPreferenceDataStore,
) : SyncRepository {
    override suspend fun syncToMarkdown(): RequestResult<String> {
        return withContext(Dispatchers.IO) {
            try {
                val syncEnabled = preferenceDataStore.getSyncEnabled.first()
                if (!syncEnabled) {
                    return@withContext RequestResult.Error(context.getString(R.string.sync_disabled))
                }

                val filePath = preferenceDataStore.getSyncFilePath.first()
                if (filePath.isEmpty()) {
                    return@withContext RequestResult.Error(context.getString(R.string.sync_file_not_selected))
                }

                if (filePath.startsWith("content://") &&
                    !SafPermissionHelper.hasPersistedWritePermission(context, filePath)
                ) {
                    return@withContext RequestResult.Error(context.getString(R.string.sync_permission_expired))
                }

                val count = deeprQueries.countDeepr().executeAsOne()
                if (count == 0L) {
                    return@withContext RequestResult.Error(context.getString(R.string.no_data_to_export))
                }

                val dataToSync = deeprQueries.listDeeprWithTagsAsc().executeAsList()
                if (dataToSync.isEmpty()) {
                    return@withContext RequestResult.Error(context.getString(R.string.no_data_available_export))
                }

                val outputStream =
                    SafPermissionHelper.openWritableSafStream(context, filePath.toUri())
                        ?: return@withContext RequestResult.Error(context.getString(R.string.sync_failed, ""))

                outputStream.use { stream ->
                    writeMarkdownData(stream, dataToSync)
                }
                recordSyncTime()
                RequestResult.Success(
                    context.getString(
                        R.string.sync_success,
                        SafPermissionHelper.formatUriForDisplay(filePath),
                    ),
                )
            } catch (e: SecurityException) {
                val detail = e.localizedMessage?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                RequestResult.Error(context.getString(R.string.sync_permission_denied, detail))
            } catch (e: Exception) {
                val detail = e.localizedMessage?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                RequestResult.Error(context.getString(R.string.sync_failed, detail))
            }
        }
    }

    override suspend fun validateMarkdownFile(filePath: String): RequestResult<Boolean> {
        return withContext(Dispatchers.IO) {
            try {
                if (filePath.isEmpty()) {
                    return@withContext RequestResult.Error(context.getString(R.string.no_file_path_provided))
                }

                val content =
                    if (filePath.startsWith("content://")) {
                        if (!SafPermissionHelper.hasPersistedReadPermission(context, filePath)) {
                            return@withContext RequestResult.Error(context.getString(R.string.sync_permission_expired))
                        }
                        context.contentResolver
                            .openInputStream(filePath.toUri())
                            ?.bufferedReader()
                            ?.use { it.readText() }
                            .orEmpty()
                    } else {
                        val file = File(filePath)
                        if (!file.exists()) {
                            return@withContext RequestResult.Success(true)
                        }
                        file.readText()
                    }

                val isValid = isValidMarkdownTable(content)

                if (isValid) {
                    RequestResult.Success(true)
                } else {
                    RequestResult.Error(context.getString(R.string.invalid_markdown_format))
                }
            } catch (e: SecurityException) {
                val detail = e.localizedMessage?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                RequestResult.Error(context.getString(R.string.sync_permission_denied, detail))
            } catch (e: Exception) {
                val detail = e.localizedMessage?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
                RequestResult.Error(context.getString(R.string.file_validation_error, detail))
            }
        }
    }

    override suspend fun recordSyncTime() {
        val currentTime = System.currentTimeMillis()
        preferenceDataStore.setLastSyncTime(currentTime)
    }

    private fun writeMarkdownData(
        file: OutputStream,
        data: List<ListDeeprWithTagsAsc>,
    ) {
        file.use { outputStream ->
            outputStream.bufferedWriter().use { writer ->
                // Write header comment with sync time
                val syncTime =
                    SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
                writer.write("<!-- Deepr Sync File - Do not modify the table structure -->\n")
                writer.write("<!-- Last Synced: $syncTime -->\n")
                writer.write("# Deeplinks\n\n")
                writer.write("**Last Sync:** $syncTime\n\n")
                writer.write("**Warning:** Please maintain the markdown table format when editing this file.\n\n")

                // Write markdown table header
                writer.write("| Name | Link | Created At | Opened Count | Notes | Tags | Profile | Archived |\n")
                writer.write("|------|------|------------|--------------|-------|------|---------|----------|\n")

                // Write data rows
                data.forEach { item ->
                    val escapedName = item.name.replace("|", "\\|").replace("\n", " ")
                    val escapedLink = item.link.replace("|", "\\|").replace("\n", " ")
                    val escapedNotes = item.notes.replace("|", "\\|").replace("\n", " ")
                    val escapedProfile = item.profileName.replace("|", "\\|").replace("\n", " ")
                    val archivedLabel = if (item.profileIsArchived == 1L) "true" else "false"

                    // Format tags as hashtags
                    val tags =
                        if (item.tagsNames.isNullOrEmpty()) {
                            ""
                        } else {
                            item.tagsNames
                                .split(", ")
                                .filter { it.isNotEmpty() }
                                .joinToString(" ") { "#${it.replace(" ", "").replace("|", "")}" }
                        }

                    val row =
                        "| $escapedName | $escapedLink | ${item.createdAt} | ${item.openedCount} | $escapedNotes | $tags | $escapedProfile | $archivedLabel |\n"
                    writer.write(row)
                }

                writer.write("\n<!-- End of Deepr Sync Data -->\n")
            }
        }
    }

    private fun isValidMarkdownTable(content: String): Boolean {
        if (content.isEmpty()) return true // Empty file is valid

        val lines = content.lines()
        var foundHeader = false
        var foundSeparator = false

        for (line in lines) {
            val trimmedLine = line.trim()
            if (trimmedLine.startsWith("| Name | Link | Created At | Opened Count | Notes | Tags")) {
                foundHeader = true
            } else if (foundHeader && trimmedLine.startsWith("|------|------|------------|--------------|-------|------")) {
                foundSeparator = true
                break
            }
        }

        return foundHeader && foundSeparator
    }
}

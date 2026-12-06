package com.yogeshpaliyal.deepr

import android.app.Application
import android.util.Log
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.android.AndroidSqliteDriver
import app.cash.sqldelight.logs.LogSqliteDriver
import com.yogeshpaliyal.deepr.analytics.AnalyticsManager
import com.yogeshpaliyal.deepr.analytics.AnalyticsManagerFactoryImpl
import com.yogeshpaliyal.deepr.backup.AutoBackupWorker
import com.yogeshpaliyal.deepr.backup.ExportRepository
import com.yogeshpaliyal.deepr.backup.ExportRepositoryImpl
import com.yogeshpaliyal.deepr.backup.ImportRepository
import com.yogeshpaliyal.deepr.backup.ImportRepositoryImpl
import com.yogeshpaliyal.deepr.caldav.CalDavSyncManager
import com.yogeshpaliyal.deepr.caldav.CalDavSyncManagerFactoryImpl
import com.yogeshpaliyal.deepr.data.HtmlParser
import com.yogeshpaliyal.deepr.data.LinkRepository
import com.yogeshpaliyal.deepr.data.LinkRepositoryImpl
import com.yogeshpaliyal.deepr.data.NetworkRepository
import com.yogeshpaliyal.deepr.gdrive.DriveSyncManager
import com.yogeshpaliyal.deepr.gdrive.DriveSyncManagerFactoryImpl
import com.yogeshpaliyal.deepr.preference.AppPreferenceDataStore
import com.yogeshpaliyal.deepr.review.ReviewManager
import com.yogeshpaliyal.deepr.review.ReviewManagerFactory
import com.yogeshpaliyal.deepr.server.LocalServerRepository
import com.yogeshpaliyal.deepr.server.LocalServerRepositoryImpl
import com.yogeshpaliyal.deepr.server.LocalServerTransferLink
import com.yogeshpaliyal.deepr.sync.SyncRepository
import com.yogeshpaliyal.deepr.sync.SyncRepositoryImpl
import com.yogeshpaliyal.deepr.viewmodel.AccountViewModel
import com.yogeshpaliyal.deepr.viewmodel.LocalServerViewModel
import com.yogeshpaliyal.deepr.viewmodel.TransferLinkLocalServerViewModel
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import org.koin.android.ext.koin.androidContext
import org.koin.core.context.startKoin
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

class DeeprApplication : Application() {
    override fun onCreate() {
        super.onCreate()

        val appModule =
            module {
                // Provide the Android-specific SqlDriver
                single<SqlDriver> {
                    LogSqliteDriver(
                        AndroidSqliteDriver(
                            schema = DeeprDB.Schema,
                            context = this@DeeprApplication,
                            name = "deepr.db",
                            callback =
                                object : AndroidSqliteDriver.Callback(DeeprDB.Schema) {
                                    override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                                        super.onOpen(db)
                                        db.setForeignKeyConstraintsEnabled(true)
                                    }

                                    override fun onUpgrade(
                                        db: androidx.sqlite.db.SupportSQLiteDatabase,
                                        oldVersion: Int,
                                        newVersion: Int,
                                    ) {
                                        if (oldVersion < 15) {
                                            super.onUpgrade(db, oldVersion, minOf(newVersion, 15))
                                        }
                                        if (newVersion >= 18) {
                                            ensureCalDavAndArchiveSchema(db)
                                        } else if (oldVersion >= 15) {
                                            super.onUpgrade(db, oldVersion, newVersion)
                                        }
                                    }

                                    override fun onDowngrade(
                                        db: androidx.sqlite.db.SupportSQLiteDatabase,
                                        oldVersion: Int,
                                        newVersion: Int,
                                    ) {
                                        if (oldVersion >= 16 && newVersion >= 16) {
                                            ensureCalDavAndArchiveSchema(db)
                                        } else {
                                            super.onDowngrade(db, oldVersion, newVersion)
                                        }
                                    }

                                    private fun hasColumn(
                                        db: androidx.sqlite.db.SupportSQLiteDatabase,
                                        tableName: String,
                                        columnName: String,
                                    ): Boolean {
                                        val cursor = db.query("PRAGMA table_info($tableName)")
                                        cursor.use {
                                            val nameIdx = it.getColumnIndex("name")
                                            while (it.moveToNext()) {
                                                if (nameIdx >= 0 && it.getString(nameIdx) == columnName) {
                                                    return true
                                                }
                                            }
                                        }
                                        return false
                                    }

                                    private fun ensureCalDavAndArchiveSchema(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                                        if (!hasColumn(db, "Deepr", "syncUid")) {
                                            db.execSQL("ALTER TABLE Deepr ADD COLUMN syncUid TEXT NOT NULL DEFAULT ''")
                                        }
                                        if (!hasColumn(db, "Deepr", "syncEtag")) {
                                            db.execSQL("ALTER TABLE Deepr ADD COLUMN syncEtag TEXT NOT NULL DEFAULT ''")
                                        }
                                        if (!hasColumn(db, "Deepr", "updatedAt")) {
                                            db.execSQL("ALTER TABLE Deepr ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")
                                        }
                                        if (!hasColumn(db, "Deepr", "lastSyncedAt")) {
                                            db.execSQL("ALTER TABLE Deepr ADD COLUMN lastSyncedAt INTEGER NOT NULL DEFAULT 0")
                                        }
                                        db.execSQL(
                                            "UPDATE Deepr SET updatedAt = CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER) WHERE updatedAt = 0",
                                        )
                                        db.execSQL("CREATE INDEX IF NOT EXISTS idx_deepr_syncUid ON Deepr(syncUid)")
                                        db.execSQL(
                                            """
                                            CREATE TABLE IF NOT EXISTS DeletedSyncItem (
                                                id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                                                syncUid TEXT NOT NULL UNIQUE,
                                                deletedAt INTEGER NOT NULL DEFAULT 0
                                            )
                                            """.trimIndent(),
                                        )
                                        db.execSQL(
                                            """
                                            CREATE TRIGGER IF NOT EXISTS trg_deepr_after_insert
                                            AFTER INSERT ON Deepr
                                            WHEN new.updatedAt = 0
                                            BEGIN
                                                UPDATE Deepr
                                                SET updatedAt = CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)
                                                WHERE id = new.id;
                                            END
                                            """.trimIndent(),
                                        )
                                        db.execSQL(
                                            """
                                            CREATE TRIGGER IF NOT EXISTS trg_deepr_after_update
                                            AFTER UPDATE OF link, name, notes, thumbnail, isFavourite, profileId, targetApp ON Deepr
                                            BEGIN
                                                UPDATE Deepr
                                                SET updatedAt = CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)
                                                WHERE id = new.id;
                                            END
                                            """.trimIndent(),
                                        )
                                        db.execSQL(
                                            """
                                            CREATE TRIGGER IF NOT EXISTS trg_deepr_after_delete
                                            AFTER DELETE ON Deepr
                                            WHEN old.syncUid != ''
                                            BEGIN
                                                INSERT OR REPLACE INTO DeletedSyncItem (syncUid, deletedAt)
                                                VALUES (old.syncUid, CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER));
                                            END
                                            """.trimIndent(),
                                        )
                                        db.execSQL(
                                            """
                                            CREATE TRIGGER IF NOT EXISTS trg_linktags_after_insert
                                            AFTER INSERT ON LinkTags
                                            BEGIN
                                                UPDATE Deepr
                                                SET updatedAt = CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)
                                                WHERE id = new.linkId;
                                            END
                                            """.trimIndent(),
                                        )
                                        db.execSQL(
                                            """
                                            CREATE TRIGGER IF NOT EXISTS trg_linktags_after_delete
                                            AFTER DELETE ON LinkTags
                                            BEGIN
                                                UPDATE Deepr
                                                SET updatedAt = CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)
                                                WHERE id = old.linkId;
                                            END
                                            """.trimIndent(),
                                        )
                                        db.execSQL(
                                            """
                                            CREATE TRIGGER IF NOT EXISTS trg_tags_after_update
                                            AFTER UPDATE OF name, isGlobal ON Tags
                                            BEGIN
                                                UPDATE Deepr
                                                SET updatedAt = CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)
                                                WHERE id IN (SELECT linkId FROM LinkTags WHERE tagId = new.id);
                                            END
                                            """.trimIndent(),
                                        )
                                        db.execSQL(
                                            """
                                            CREATE TRIGGER IF NOT EXISTS trg_tagprofiles_after_insert
                                            AFTER INSERT ON TagProfiles
                                            BEGIN
                                                UPDATE Deepr
                                                SET updatedAt = CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)
                                                WHERE id IN (SELECT linkId FROM LinkTags WHERE tagId = new.tagId);
                                            END
                                            """.trimIndent(),
                                        )
                                        db.execSQL(
                                            """
                                            CREATE TRIGGER IF NOT EXISTS trg_tagprofiles_after_delete
                                            AFTER DELETE ON TagProfiles
                                            BEGIN
                                                UPDATE Deepr
                                                SET updatedAt = CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)
                                                WHERE id IN (SELECT linkId FROM LinkTags WHERE tagId = old.tagId);
                                            END
                                            """.trimIndent(),
                                        )
                                        if (!hasColumn(db, "Profile", "isArchived")) {
                                            db.execSQL("ALTER TABLE Profile ADD COLUMN isArchived INTEGER NOT NULL DEFAULT 0")
                                        }
                                        db.execSQL(
                                            """
                                            CREATE TRIGGER IF NOT EXISTS trg_profile_after_update_archived
                                            AFTER UPDATE OF isArchived ON Profile
                                            BEGIN
                                                UPDATE Deepr
                                                SET updatedAt = CAST((julianday('now') - 2440587.5) * 86400000 AS INTEGER)
                                                WHERE profileId = new.id;
                                            END
                                            """.trimIndent(),
                                        )
                                    }
                                },
                        ),
                    ) {
                        Log.d("loggingDB", it)
                    }
                }

                // Provide the Database instance
                single {
                    DeeprDB(get())
                }

                // Provide the generated queries from the database.
                // Replace `accountQueries` if your table has a different name.
                single<DeeprQueries> {
                    val database = get<DeeprDB>()
                    database.deeprQueries
                }

                single { AppPreferenceDataStore(androidContext()) }

                single<CalDavSyncManager> {
                    CalDavSyncManagerFactoryImpl.create(androidContext(), get(), get(), get())
                }

                single<LinkRepository> { LinkRepositoryImpl(androidContext(), get(), get()) }

                single<ExportRepository> { ExportRepositoryImpl(androidContext(), get(), get()) }
                single<DriveSyncManager> { DriveSyncManagerFactoryImpl.create(androidContext(), get()) }

                single<ImportRepository> { ImportRepositoryImpl(androidContext(), get(), get()) }

                single<SyncRepository> { SyncRepositoryImpl(androidContext(), get(), get()) }

                single<AutoBackupWorker> { AutoBackupWorker(androidContext(), get(), get()) }

                single {
                    HttpClient(CIO) {
                        install(ContentNegotiation) {
                            json(
                                Json {
                                    prettyPrint = true
                                    isLenient = true
                                    ignoreUnknownKeys = true
                                },
                            )
                        }
                    }
                }

                single {
                    CoroutineScope(SupervisorJob() + Dispatchers.IO)
                }

                viewModelOf(::AccountViewModel)

                single {
                    HtmlParser()
                }

                single {
                    NetworkRepository(get())
                }

                single<LocalServerRepository> {
                    LocalServerRepositoryImpl(
                        androidContext(),
                        get(),
                        get(),
                        get(),
                        get(),
                        get(),
                        get(),
                    )
                }

                factory {
                    LocalServerTransferLink(
                        androidContext(),
                        get(),
                        get(),
                        get(),
                        get(),
                        get(),
                        get(),
                    )
                }

                viewModel {
                    LocalServerViewModel(get())
                }

                single<ReviewManager> {
                    ReviewManagerFactory.create()
                }

                viewModel {
                    TransferLinkLocalServerViewModel(get())
                }
                single<AnalyticsManager> {
                    AnalyticsManagerFactoryImpl.create(get())
                }
            }

        startKoin {
            // Provide Android context to Koin
            androidContext(this@DeeprApplication)

            modules(appModule)
        }
    }
}

package com.antivocale.app.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.io.File

/**
 * Proves the v2 -> v3 logs migration (TASK-205) runs cleanly and passes Room's runtime
 * schema validation — the exact check that throws `IllegalStateException: Migration didn't
 * properly handle: LogEntity` when the migration output doesn't match the @Database expectation.
 *
 * The v2 schema is hand-crafted here because `exportSchema` was off at v2, so no v2 schema
 * asset exists. We then open the file with the production [AppDatabase] + its real migrations;
 * Room runs [AppDatabase.MIGRATION_2_3] and validates the result against the v3 entity.
 *
 * What this guards: that MIGRATION_2_3 actually runs, the seed row survives, and Room opens
 * the DB at v3 without throwing — catching broken migration SQL, a missing migration, or
 * entity/migration drift that Room enforces (e.g. a missing column).
 *
 * Calibrated (2026-06-28, after a real device crash): Room 2.7.1 tolerates a column DEFAULT
 * declared in the migration but absent from the entity (it only validates defaults the entity
 * explicitly declares via @ColumnInfo). An earlier revision added @ColumnInfo(defaultValue="0")
 * to LogEntity "for consistency" — that was WRONG: it changed Room's v3 identity hash WITHOUT a
 * version bump, so existing v3 installs (same version, different hash) crashed at startup with
 * "Room cannot verify the data integrity". Reverted. The 06-14 migration as written (entity with
 * Kotlin defaults, no @ColumnInfo) is correct; this test guards that it runs, the row survives,
 * and Room opens at v3.
 */
/** Every migration in order: the chain each test walks grows with each release. */
private val ALL_MIGRATIONS = arrayOf(
    AppDatabase.MIGRATION_1_2, AppDatabase.MIGRATION_2_3, AppDatabase.MIGRATION_3_4,
    AppDatabase.MIGRATION_4_5, AppDatabase.MIGRATION_5_6, AppDatabase.MIGRATION_6_7,
    AppDatabase.MIGRATION_7_8, AppDatabase.MIGRATION_8_9, AppDatabase.MIGRATION_9_10,
    AppDatabase.MIGRATION_10_11, AppDatabase.MIGRATION_11_12, AppDatabase.MIGRATION_12_13,
    AppDatabase.MIGRATION_13_14, AppDatabase.MIGRATION_14_15,
    AppDatabase.MIGRATION_15_16, AppDatabase.MIGRATION_16_17, AppDatabase.MIGRATION_17_18,
    AppDatabase.MIGRATION_18_19, AppDatabase.MIGRATION_19_20,
    AppDatabase.MIGRATION_20_21, AppDatabase.MIGRATION_21_22,
)

@RunWith(AndroidJUnit4::class)
class AppDatabaseMigrationTest {

    private lateinit var context: Context
    private lateinit var dbFile: File
    private var db: AppDatabase? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        dbFile = context.getDatabasePath(DB_NAME)
        dbFile.parentFile?.mkdirs()
        dbFile.delete()
    }

    @After
    fun tearDown() {
        // Room's close() cancels its internal coroutine scope; on Robolectric that surfaces
        // as a benign JobCancellationException. Swallow it so cleanup can't mask the result.
        try { db?.close() } catch (_: Exception) {}
        db = null
        if (dbFile.exists()) dbFile.delete()
    }

    @Test
    fun migrate_2_to_3_preservesRowAndPassesSchemaValidation() {
        seedV2Database()

        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        // Opening + querying triggers the full chain and Room's runtime schema validation.
        // If the migration SQL is broken or a column is missing, Room throws here.
        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }

        assertNotNull("Seed row must survive the migration", row)
        assertEquals("task-1", row!!.taskId)
        assertEquals("SUCCESS", row.status)
        // Columns added by MIGRATION_2_3 default to 0/false for pre-existing rows.
        assertFalse("isPartial should default to false for a v2 row", row.isPartial)
        assertEquals(0, row.failedChunkCount)
        // Column added by MIGRATION_3_4 defaults to NULL for pre-existing rows (GH #45).
        assertNull("modelName should default to null for a v2 row", row.modelName)
    }

    /** MIGRATION_3_4 (GH #45) must run and preserve rows. */
    @Test
    fun migrate_3_to_4_preservesRowAndPassesSchemaValidation() {
        // Seed a v3 database by running the 2->3 chain first, then 3->4 on top.
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("modelName must be null after the v4 migration for old rows", row!!.modelName)
    }

    /** MIGRATION_4_5 (TASK-276 AC3) must run and preserve rows. */
    @Test
    fun migrate_4_to_5_preservesRowAndPassesSchemaValidation() {
        // Seed a v2 database, then run the full chain 1->5 on top.
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("rawTranscript must be null after the v5 migration for old rows", row!!.rawTranscript)

        // Round-trip: a row carrying the new column survives write + read.
        // The entity is built directly: the seeded legacy type 'TRANSCRIPTION'
        // predates the TEXT/AUDIO enum and does not round-trip toLogEntry().
        runBlocking {
            db!!.logDao().update(row.copy(
                rawTranscript = "привет как дела", result = "Привет, как дела?"))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals("привет как дела", updated!!.rawTranscript)
        assertEquals("Привет, как дела?", updated.result)
    }

    /** MIGRATION_5_6 (TASK-121.4) must run and preserve rows. */
    @Test
    fun migrate_5_to_6_preservesRowAndPassesSchemaValidation() {
        // Seed a v2 database, then run the full chain 1->6 on top.
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("summary must be null after the v6 migration for old rows", row!!.summary)

        // Round-trip: a row carrying the new column survives write + read
        // (same direct-entity note as the 4->5 test above).
        runBlocking {
            db!!.logDao().update(row.copy(
                result = "lunghissima trascrizione", summary = "Riassunto breve."))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals("Riassunto breve.", updated!!.summary)
        assertEquals("lunghissima trascrizione", updated.result)
    }

    /** MIGRATION_6_7 (TASK-494) must run, preserve rows, and default null. */
    @Test
    fun migrate_6_to_7_preservesRowAndPassesSchemaValidation() {
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("skip reason must default null for pre-v7 rows", row!!.summarySkipReason)

        runBlocking {
            db!!.logDao().update(row.copy(
                result = "trascrizione lunga", summarySkipReason = "guards"))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals("guards", updated!!.summarySkipReason)
    }

    /** MIGRATION_7_8 (GH #92) must run, preserve rows, and default null. */
    @Test
    fun migrate_7_to_8_preservesRowAndPassesSchemaValidation() {
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("segments must default null for pre-v8 rows", row!!.segments)

        runBlocking {
            db!!.logDao().update(row.copy(
                result = "trascrizione lunga",
                segments = "[{\"startMs\":0,\"endMs\":4000,\"text\":\"ciao\"}]"))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals(
            "[{\"startMs\":0,\"endMs\":4000,\"text\":\"ciao\"}]",
            updated!!.segments
        )
    }

    /** MIGRATION_8_9 (TASK-570) must run, preserve rows, and default null. */
    @Test
    fun migrate_8_to_9_preservesRowAndPassesSchemaValidation() {
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("failureContext must default null for pre-v9 rows", row!!.failureContext)

        runBlocking {
            db!!.logDao().update(row.copy(status = "ERROR",
                failureContext = """{"errorClass":"PipelineFailure","decodedSeconds":1380.0}"""))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals("PipelineFailure",
            FailureContextJson.fromJson(updated!!.failureContext)!!.errorClass)
    }

    /** MIGRATION_9_10 (TASK-512) must run, preserve rows, and default null. */
    @Test
    fun migrate_9_to_10_preservesRowAndPassesSchemaValidation() {
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("processingContext must default null for pre-v10 rows", row!!.processingContext)

        runBlocking {
            db!!.logDao().update(row.copy(status = "SUCCESS",
                processingContext = """{"decodePath":"pipeline","totalChunks":157,"chunkCapSeconds":60}"""))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals("pipeline",
            ProcessingContextConverter.fromJson(updated!!.processingContext)!!.decodePath)
    }

    /** MIGRATION_10_11 (TASK-546) must run, preserve rows, and default null. */
    @Test
    fun migrate_10_to_11_preservesRowAndPassesSchemaValidation() {
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("detectedLanguage must default null for pre-v11 rows", row!!.detectedLanguage)
        assertNull("languagePin must default null for pre-v11 rows", row.languagePin)

        runBlocking {
            db!!.logDao().update(row.copy(detectedLanguage = "en", languagePin = "auto"))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals("en", updated!!.detectedLanguage)
        assertEquals("auto", updated.languagePin)
    }

    /**
     * TASK-820 (GH #128): v14 adds the three save-outcome columns; pre-v14
     * rows must read as "no save ran" (all null), and the row-scoped setter
     * the completion paths call must persist through the entity mapping.
     */
    @Test
    fun migrate_13_to_14_addsSaveOutcomeColumns_andSetterPersists() {
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("savedFolderName defaults null pre-v14", row!!.savedFolderName)
        assertNull("savedFileName defaults null pre-v14", row.savedFileName)
        assertNull("saveFailureReason defaults null pre-v14", row.saveFailureReason)

        runBlocking {
            db!!.logDao().setSaveOutcome("task-1", "Download", "note.srt", null)
        }
        val saved = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals("Download", saved!!.savedFolderName)
        assertEquals("note.srt", saved.savedFileName)
        assertNull(saved.saveFailureReason)

        runBlocking {
            db!!.logDao().setSaveOutcome("task-1", null, null, "permission revoked")
        }
        val failed = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNull(failed!!.savedFolderName)
        assertEquals("permission revoked", failed.saveFailureReason)
    }

    /**
     * R3 (v17): the request-origin columns are nullable with no default;
     * pre-v17 rows must read as "unknown origin" (all null) and a whole-row
     * update must persist the origin through the entity mapping.
     */
    @Test
    fun migrate_16_to_17_addsSourceOriginColumns_nullForOldRows() {
        seedV2Database()
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertNotNull(row)
        assertNull("sourceKind defaults null pre-v17", row!!.sourceKind)
        assertNull("sourceFolderKey defaults null pre-v17", row.sourceFolderKey)
        assertNull("sourceFolderName defaults null pre-v17", row.sourceFolderName)
        assertNull("sourceSubPath defaults null pre-v17", row.sourceSubPath)

        runBlocking {
            db!!.logDao().update(row.copy(
                sourceKind = "folder_watch", sourceFolderKey = "tree:primary:Voice",
                sourceFolderName = "Voice", sourceSubPath = "2026/11"))
        }
        val updated = runBlocking { db!!.logDao().getByTaskId("task-1") }
        assertEquals("folder_watch", updated!!.sourceKind)
        assertEquals("tree:primary:Voice", updated.sourceFolderKey)
        assertEquals("Voice", updated.sourceFolderName)
        assertEquals("2026/11", updated.sourceSubPath)
    }

    /** Start from the shipped fork schema, which already owns the v17 origin columns. */
    @Test
    fun migrate_17_to_18_preservesOriginAndCreatesSessionTables() {
        val schema = File("schemas/com.antivocale.app.data.local.AppDatabase/17.json")
        val exported = org.json.JSONObject(schema.readText()).getJSONObject("database")
        val logs = exported.getJSONArray("entities").getJSONObject(0)
        SQLiteDatabase.openOrCreateDatabase(dbFile, null).use { sql ->
            fun create(statement: String) = sql.execSQL(statement.replace("\${TABLE_NAME}", "logs"))
            create(logs.getString("createSql"))
            val indices = logs.getJSONArray("indices")
            for (i in 0 until indices.length()) create(indices.getJSONObject(i).getString("createSql"))
            val setup = exported.getJSONArray("setupQueries")
            for (i in 0 until setup.length()) sql.execSQL(setup.getString(i))
            sql.execSQL(
                "INSERT INTO logs (id, timestamp, taskId, type, status, prompt, result, durationMs, " +
                    "audioDurationSeconds, isPartial, failedChunkCount, switchedToSibling, sourceKind, " +
                    "sourceFolderKey, sourceFolderName, sourceSubPath) VALUES " +
                    "('log-1', 1, 'task-1', 'TRANSCRIPTION', 'SUCCESS', '', 'sample', 10, 1.0, " +
                    "0, 0, 0, 'folder_watch', 'key', 'Voice', 'sub')"
            )
            sql.version = exported.getInt("version")
        }
        db = Room.databaseBuilder(context, AppDatabase::class.java, DB_NAME)
            .addMigrations(*ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()

        val row = requireNotNull(runBlocking { db!!.logDao().getByTaskId("task-1") })
        assertEquals("sample", row.result)
        assertEquals("folder_watch", row.sourceKind)
        assertEquals("key", row.sourceFolderKey)
        assertEquals("Voice", row.sourceFolderName)
        assertEquals("sub", row.sourceSubPath)
        assertNull("An old recording has no known origin time", row.originTimestampMs)
        runBlocking { db!!.logDao().update(row.copy(originTimestampMs = 12345L)) }
        assertEquals(12345L, runBlocking { db!!.logDao().getByTaskId("task-1")?.originTimestampMs })

        runBlocking {
            db!!.sessionDao().upsertSession(
                TranscriptionSessionEntity(
                    taskId = "task-1",
                    filePath = "/data/shared_audio/note.m4a",
                    fileSizeBytes = 1024L,
                    fileMtimeMs = 42L,
                    backendId = "parakeet",
                    modelPath = "/models/parakeet-tdt",
                    source = "SHARE",
                    state = TranscriptionSessionEntity.STATE_ACTIVE,
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )
            )
            db!!.sessionDao().insertChunk(
                SessionChunkEntity(
                    taskId = "task-1",
                    startSample = 0L,
                    endSample = 160_000L,
                    text = "primo pezzo",
                )
            )
        }
        assertEquals(160_000L, runBlocking { db!!.sessionDao().contiguousPrefixEnd("task-1") })
    }

    /**
     * TASK-1046: the noProgressParkCount default for pre-v20 rows. The
     * migration KDoc claims "pre-v20 sessions have never seen a
     * no-progress park"; this pins it against the REAL v19 column set
     * (the 19.json schema DDL, hand-seeded through a framework helper so
     * the ALTER runs in isolation, not behind Room's full opening chain):
     * a v19-shaped parked row survives MIGRATION_19_20 reading 0. A future
     * edit that flips the DEFAULT or drops the NOT NULL clause fails here
     * instead of silently pre-arming the resume gate on every upgrade.
     */
    @Test
    fun migrate_19_to_20_defaultsNoProgressParkCountToZero() {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(19) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE transcription_sessions (" +
                                "taskId TEXT NOT NULL, filePath TEXT NOT NULL, " +
                                "fileSizeBytes INTEGER NOT NULL, fileMtimeMs INTEGER NOT NULL, " +
                                "backendId TEXT NOT NULL, modelPath TEXT NOT NULL, " +
                                "languagePin TEXT, prompt TEXT NOT NULL, source TEXT NOT NULL, " +
                                "sourcePackage TEXT, senderName TEXT, state TEXT NOT NULL, " +
                                "totalOutputSamples INTEGER, accumulatedComputeMs INTEGER NOT NULL, " +
                                "failedChunkCount INTEGER NOT NULL, blankChunkCount INTEGER NOT NULL, " +
                                "retriedChunkCount INTEGER NOT NULL, crashAtOffsetCount INTEGER NOT NULL, " +
                                "createdAtMs INTEGER NOT NULL, updatedAtMs INTEGER NOT NULL, " +
                                "PRIMARY KEY(taskId))")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build())
        val raw = helper.writableDatabase
        raw.execSQL(
            "INSERT INTO transcription_sessions (taskId, filePath, fileSizeBytes, " +
                "fileMtimeMs, backendId, modelPath, prompt, source, state, " +
                "accumulatedComputeMs, failedChunkCount, blankChunkCount, retriedChunkCount, " +
                "crashAtOffsetCount, createdAtMs, updatedAtMs) VALUES " +
                "('v19-1', '/x/a.m4a', 1, 2, 'whisper', '/m', '', 'share', 'PAUSED_SYSTEM', " +
                "0, 0, 0, 0, 0, 1, 1)")
        AppDatabase.MIGRATION_19_20.migrate(raw)
        raw.query("SELECT noProgressParkCount FROM transcription_sessions WHERE taskId = 'v19-1'").use { c ->
            assertTrue("the seed row must survive the ALTER", c.moveToFirst())
            assertEquals("pre-v20 sessions read zero no-progress parks", 0, c.getInt(0))
        }
        helper.close()
    }

    /** MIGRATION_20_21 (TASK-1088) must run, preserve rows, and default the hint to auto. */
    @Test
    fun migrate_20_to_22_defaultsSpeakerCountHintAndChunkCap() {
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context)
                .name(dbFile.absolutePath)
                .callback(object : SupportSQLiteOpenHelper.Callback(20) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        db.execSQL(
                            "CREATE TABLE transcription_sessions (" +
                                "taskId TEXT NOT NULL, filePath TEXT NOT NULL, " +
                                "fileSizeBytes INTEGER NOT NULL, fileMtimeMs INTEGER NOT NULL, " +
                                "backendId TEXT NOT NULL, modelPath TEXT NOT NULL, " +
                                "languagePin TEXT, prompt TEXT NOT NULL, source TEXT NOT NULL, " +
                                "sourcePackage TEXT, senderName TEXT, state TEXT NOT NULL, " +
                                "totalOutputSamples INTEGER, accumulatedComputeMs INTEGER NOT NULL, " +
                                "failedChunkCount INTEGER NOT NULL, blankChunkCount INTEGER NOT NULL, " +
                                "retriedChunkCount INTEGER NOT NULL, crashAtOffsetCount INTEGER NOT NULL, " +
                                "noProgressParkCount INTEGER NOT NULL DEFAULT 0, " +
                                "createdAtMs INTEGER NOT NULL, updatedAtMs INTEGER NOT NULL, " +
                                "PRIMARY KEY(taskId))")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                })
                .build())
        val raw = helper.writableDatabase
        raw.execSQL(
            "INSERT INTO transcription_sessions (taskId, filePath, fileSizeBytes, " +
                "fileMtimeMs, backendId, modelPath, prompt, source, state, " +
                "accumulatedComputeMs, failedChunkCount, blankChunkCount, retriedChunkCount, " +
                "crashAtOffsetCount, noProgressParkCount, createdAtMs, updatedAtMs) VALUES " +
                "('v20-1', '/x/a.m4a', 1, 2, 'whisper', '/m', '', 'share', 'PAUSED_SYSTEM', " +
                "0, 0, 0, 0, 0, 0, 1, 1)")
        AppDatabase.MIGRATION_20_21.migrate(raw)
        raw.query("SELECT speakerCountHint FROM transcription_sessions WHERE taskId = 'v20-1'").use { c ->
            assertTrue("the seed row must survive the ALTER", c.moveToFirst())
            assertEquals("pre-v21 sessions read zero hint (auto)", 0, c.getInt(0))
        }
        raw.execSQL("UPDATE transcription_sessions SET speakerCountHint = 2 WHERE taskId = 'v20-1'")
        AppDatabase.MIGRATION_21_22.migrate(raw)
        raw.query("SELECT speakerCountHint, chunkCapSeconds FROM transcription_sessions WHERE taskId = 'v20-1'").use { c ->
            assertTrue(c.moveToFirst())
            assertEquals(2, c.getInt(0))
            assertTrue("pre-v22 sessions have no recorded chunk cap", c.isNull(1))
        }
        helper.close()
    }

    /** A fresh v3 DB (no migration) must also be internally consistent with the entity. */
    @Test
    fun fresh_v3_database_isConsistent() {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()

        runBlocking {
            db!!.logDao().insert(
                sampleLog(id = "fresh-1", taskId = "task-fresh", isPartial = true, failedChunkCount = 2)
            )
        }
        val row = runBlocking { db!!.logDao().getByTaskId("task-fresh") }

        assertNotNull(row)
        assertEquals(true, row!!.isPartial)
        assertEquals(2, row.failedChunkCount)
    }

    /**
     * Builds the pre-v3 schema directly via SQLite: the 12 columns LogEntity had before
     * isPartial/failedChunkCount were added, plus the timestamp index Room expects.
     */
    private fun seedV2Database() {
        val sql = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        sql.execSQL(
            """
            CREATE TABLE logs (
                id TEXT NOT NULL,
                timestamp INTEGER NOT NULL,
                taskId TEXT NOT NULL,
                type TEXT NOT NULL,
                status TEXT NOT NULL,
                prompt TEXT NOT NULL,
                result TEXT NOT NULL,
                errorMessage TEXT,
                durationMs INTEGER NOT NULL,
                filePath TEXT,
                audioDurationSeconds REAL NOT NULL,
                sourcePackageName TEXT,
                PRIMARY KEY(id)
            )
            """.trimIndent()
        )
        sql.execSQL("CREATE INDEX index_logs_timestamp ON logs(timestamp)")
        sql.execSQL(
            "INSERT INTO logs (id, timestamp, taskId, type, status, prompt, result, durationMs, audioDurationSeconds) " +
                "VALUES ('log-1', 1700000000000, 'task-1', 'TRANSCRIPTION', 'SUCCESS', '', 'ciao', 1234, 5.0)"
        )
        sql.version = 2
        sql.close()
    }

    private fun sampleLog(id: String, taskId: String, isPartial: Boolean, failedChunkCount: Int) = LogEntity(
        id = id,
        timestamp = 1700000000000,
        taskId = taskId,
        type = "TRANSCRIPTION",
        status = "SUCCESS",
        result = "ciao",
        isPartial = isPartial,
        failedChunkCount = failedChunkCount
    )

    companion object {
        private const val DB_NAME = "migration-test.db"
    }
}

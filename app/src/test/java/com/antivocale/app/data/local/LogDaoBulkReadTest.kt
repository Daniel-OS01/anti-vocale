package com.antivocale.app.data.local

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** The bulk redo's reads: getByIds across the bind-limit chunking, and ids by folder key. */
@RunWith(AndroidJUnit4::class)
class LogDaoBulkReadTest {

    private lateinit var db: AppDatabase
    private lateinit var dao: LogDao

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        dao = db.logDao()
    }

    @After
    fun tearDown() {
        try { db.close() } catch (_: Exception) {}
    }

    private fun entity(i: Int, folderKey: String? = null) = LogEntity(
        id = "id-$i",
        timestamp = 1_000_000L + i,
        taskId = "task-$i",
        type = "AUDIO",
        status = "SUCCESS",
        prompt = "",
        sourceFolderKey = folderKey,
    )

    @Test
    fun `getByIds returns every requested row past the bind limit`() = runBlocking {
        val rows = (0 until 1_200).map { entity(it) }
        db.withTransaction { rows.forEach { dao.insert(it) } }
        val wanted = (0 until 1_100).map { "id-$it" } + "id-missing"
        val got = dao.getByIds(wanted)
        assertEquals((0 until 1_100).map { "id-$it" }.toSet(), got.map { it.id }.toSet())
        assertEquals(1_100, got.size)
    }

    @Test
    fun bulkReadPreservesOriginAndSpillFlagsAndBulkDeleteCascadesBothKinds() = runBlocking {
        val row = entity(1, "tree-a").copy(
            sourceKind = "folder_watch", sourceFolderName = "Voice", sourceSubPath = "2026/11",
            resultInParts = true, segmentsInParts = true, speakerSkipReason = "no_timeline",
        )
        dao.insert(row)
        dao.insert(entity(2))
        val parts = db.transcriptPartDao()
        parts.insertAll(listOf(
            TranscriptPartEntity("task-1", TranscriptPartEntity.KIND_TEXT, 0, "tail"),
            TranscriptPartEntity("task-1", TranscriptPartEntity.KIND_CUES, 0, "cues"),
            TranscriptPartEntity("task-2", TranscriptPartEntity.KIND_TEXT, 0, "other"),
        ))
        assertEquals(row, dao.getByIds(listOf(row.id)).single())
        assertEquals(1, dao.deleteByIds(List(1_000) { "missing-$it" } + row.id))
        assertEquals(0, parts.countByTaskId("task-1"))
        assertEquals(1, parts.countByTaskId("task-2"))
    }

    @Test
    fun `getByIds of no ids is empty`() = runBlocking {
        dao.insert(entity(1))
        assertEquals(emptyList<LogEntity>(), dao.getByIds(emptyList()))
    }

    @Test
    fun `getIdsByFolderKey returns only that folder's rows`() = runBlocking {
        listOf(entity(1, "tree-a"), entity(2, "tree-b"), entity(3, "tree-a"), entity(4)).forEach { dao.insert(it) }
        assertEquals(setOf("id-1", "id-3"), dao.getIdsByFolderKey("tree-a").toSet())
        assertEquals(emptyList<String>(), dao.getIdsByFolderKey("tree-none"))
    }
}

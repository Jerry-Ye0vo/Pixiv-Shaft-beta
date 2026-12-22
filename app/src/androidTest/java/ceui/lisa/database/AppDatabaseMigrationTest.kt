package ceui.lisa.database

import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Verifies the complete main-database migration chain covered by the committed schemas. */
@RunWith(AndroidJUnit4::class)
class AppDatabaseMigrationTest {

    @Test
    fun relocateOnlyMatchingDownloadAndItsCachedTags() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val db = androidx.room.Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        try {
            val dao = db.profileAnalyticsDao()
            db.downloadDao().insertDownload(DownloadEntity().apply {
                fileName = "art.jpg"
                filePath = "old"
                illustId = 42L
            })
            dao.rememberTags(ceui.pixiv.ui.profile.LocalImageTags("old", "model", "stamp", "hash", "[]", 10, 1))
            assertEquals(0, dao.relocateDownload("art.jpg", 41, "old", "new"))
            assertEquals(0, dao.relocateDownload("art.jpg", 42, "wrong", "new"))
            // An interrupted reconciliation must leave both indexes ready for journal replay.
            val interrupted = runCatching {
                db.runInTransaction(Runnable {
                    assertEquals(1, dao.relocateDownload("art.jpg", 42, "old", "new"))
                    assertEquals(1, dao.relocateTags("old", "new"))
                    throw java.util.concurrent.CancellationException()
                })
            }
            assertTrue(interrupted.exceptionOrNull() is java.util.concurrent.CancellationException)
            assertEquals("old", db.downloadDao().getPathByFileName("art.jpg"))
            assertEquals("hash", dao.findTags("old", "model")?.sha256)
            assertNull(dao.findTags("new", "model"))
            db.runInTransaction {
                assertEquals(1, dao.relocateDownload("art.jpg", 42, "old", "new"))
                assertEquals(1, dao.relocateTags("old", "new"))
            }
            assertEquals("new", db.downloadDao().getPathByFileName("art.jpg"))
            assertNull(dao.findTags("old", "model"))
            assertEquals("hash", dao.findTags("new", "model")?.sha256)
        } finally {
            db.close()
        }
    }

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun migrateEarliestCommittedSchemaToLatest() {
        helper.createDatabase(DB_NAME, EARLIEST_SCHEMA_VERSION).use { db ->
            db.execSQL(
                "INSERT INTO search_table (id, keyword, searchTime, searchType, pinned) " +
                    "VALUES (42, 'migration-sentinel', 1234, 1, 1)",
            )
            // v44 只加索引，不动数据。这里放一条下载记录当「迁移没把行删掉」的哨兵
            // （v25 的 illust_download_table 还没有 illustId / page 列，只填老列）。
            db.execSQL(
                "INSERT INTO illust_download_table (fileName, filePath, illustGson, downloadTime) " +
                    "VALUES ('migration-sentinel.png', '/x', '{}', 5678)",
            )
        }

        val db = helper.runMigrationsAndValidate(
            DB_NAME,
            AppDatabase.VERSION,
            true,
            *AppDatabase.migrations(),
        )

        db.query(
            "SELECT keyword, searchTime, searchType, pinned, previewIllustsJson " +
                "FROM search_table WHERE id = 42",
        ).use { cursor ->
            assertTrue(cursor.moveToFirst())
            assertEquals("migration-sentinel", cursor.getString(0))
            assertEquals(1234L, cursor.getLong(1))
            assertEquals(1, cursor.getInt(2))
            assertEquals(1, cursor.getInt(3))
            assertNull(cursor.getString(4))
        }

        db.query(
            "SELECT downloadTime FROM illust_download_table " +
                "WHERE fileName = 'migration-sentinel.png'",
        ).use { cursor ->
            assertTrue("v44 不该动数据，但下载记录没了", cursor.moveToFirst())
            assertEquals(5678L, cursor.getLong(0))
        }

        // v44 的六条索引必须真的建出来了。Room 的 onValidateSchema 也会查一遍，但那条失败信息
        // 只说「哪张表不对」；这里逐条点名，索引名写错时能立刻知道是哪一个。
        V44_INDICES.forEach { (table, index) ->
            assertTrue("缺少索引 $index（表 $table）", hasIndex(db, table, index))
        }

        db.close()
    }

    @Test
    fun migrateBeta15PreservesOldDownloadsAndCreatesBookmarkKnowledge() {
        val name = "beta15-to-beta16-migration.db"
        helper.createDatabase(name, 45).use { db ->
            db.execSQL("INSERT INTO illust_download_table(fileName,filePath,illustGson,downloadTime,illustId,page) VALUES('old.jpg','content://old/42','{\"id\":42}',100,42,2)")
        }
        helper.runMigrationsAndValidate(name, AppDatabase.VERSION, true, *AppDatabase.migrations()).use { db ->
            db.query("SELECT filePath,page FROM illust_download_table WHERE fileName='old.jpg'").use {
                assertTrue(it.moveToFirst()); assertEquals("content://old/42", it.getString(0)); assertEquals(2, it.getInt(1))
            }
            assertTrue(hasIndex(db, "illust_download_table", "index_illust_download_table_illustId_page_downloadTime"))
            assertTrue(hasIndex(db, "illust_download_table", "index_illust_download_table_downloadTime_fileName"))
            db.execSQL("INSERT INTO bookmark_knowledge VALUES(1,42,1)")
            db.query("SELECT bookmarked FROM bookmark_knowledge WHERE ownerUid=1 AND illustId=42").use {
                assertTrue(it.moveToFirst()); assertEquals(1, it.getInt(0))
            }
        }
    }

    @Test
    fun migrateBeta16RetainsRecordsAndAddsOnlyTheDerivedImageTagCache() {
        val name = "beta16-profile-migration.db"
        helper.createDatabase(name, 46).use { db ->
            db.execSQL("INSERT INTO illust_download_table(fileName,filePath,illustGson,downloadTime,illustId,page) VALUES('old.png','content://old/42','{\"id\":42}',100,42,2)")
            db.execSQL("INSERT INTO bookmark_knowledge VALUES(1,42,1)")
        }
        helper.runMigrationsAndValidate(name, AppDatabase.VERSION, true, *AppDatabase.migrations()).use { db ->
            db.query("SELECT filePath,page FROM illust_download_table WHERE illustId=42").use {
                assertTrue(it.moveToFirst()); assertEquals("content://old/42", it.getString(0)); assertEquals(2,it.getInt(1))
            }
            db.query("SELECT bookmarked FROM bookmark_knowledge WHERE ownerUid=1 AND illustId=42").use {
                assertTrue(it.moveToFirst()); assertEquals(1,it.getInt(0))
            }
            db.execSQL("INSERT INTO local_image_tags VALUES('content://old/42','test-model','stamp','sha','[]',10,100)")
            assertTrue(hasIndex(db,"local_image_tags","index_local_image_tags_sha256_modelVersion"))
        }
    }

    private fun hasIndex(db: SupportSQLiteDatabase, table: String, index: String): Boolean =
        db.query("PRAGMA index_list('$table')").use { cursor ->
            val nameColumn = cursor.getColumnIndexOrThrow("name")
            while (cursor.moveToNext()) {
                if (cursor.getString(nameColumn) == index) return true
            }
            false
        }

    private companion object {
        const val DB_NAME = "app-database-migration-test.db"
        const val EARLIEST_SCHEMA_VERSION = 25

        /** 与 MIGRATION_43_44 里的 CREATE INDEX 一一对应。 */
        val V44_INDICES = listOf(
            "tag_mute_table" to "index_tag_mute_table_type_searchTime_id",
            "search_table" to "index_search_table_pinned_searchTime",
            "feature_table" to "index_feature_table_dateTime",
            "illust_table" to "index_illust_table_time",
            "general_table" to "index_general_table_recordType_updatedTime_id",
            "illust_download_table" to "index_illust_download_table_downloadTime",
        )
    }
}

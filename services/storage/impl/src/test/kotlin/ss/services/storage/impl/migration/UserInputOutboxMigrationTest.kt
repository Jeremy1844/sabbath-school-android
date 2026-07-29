/*
 * Copyright (c) 2026. Adventech <info@adventech.io>
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy
 * of this software and associated documentation files (the "Software"), to deal
 * in the Software without restriction, including without limitation the rights
 * to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
 * copies of the Software, and to permit persons to whom the Software is
 * furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in
 * all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
 * IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
 * FITNESS FOR A PARTICULAR PURPOSE AND NON-INFRINGEMENT. IN NO EVENT SHALL THE
 * AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
 * LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
 * OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN
 * THE SOFTWARE.
 */

package ss.services.storage.impl.migration

import androidx.room.Room
import androidx.room.migration.Migration
import androidx.room.testing.MigrationTestHelper
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import ss.services.storage.impl.SabbathSchoolDatabase

@RunWith(AndroidJUnit4::class)
@Config(sdk = [35])
class UserInputOutboxMigrationTest {

    @get:Rule
    val migrationHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        SabbathSchoolDatabase::class.java,
    )

    @Test
    fun `33 to 34 adds only an empty outbox and privacy clear removes every user input table`() {
        val databaseName = "user-input-outbox-33-to-34"
        val databasePath = databasePath(databaseName)
        lateinit var before: UserInputState

        migrationHelper.createDatabase(databasePath, 33).use { database ->
            database.seedVersion33UserInput()
            before = database.userInputState()
            before.assertSeedCounts()
        }

        migrationHelper.runMigrationsAndValidate(
            databasePath,
            CURRENT_DATABASE_VERSION,
            true,
            outboxMigration(),
        ).use { database ->
            assertEquals(before, database.userInputState())
            assertEquals(0, database.rowCount("user_input_outbox"))
            assertTrue(database.hasTable("legacy_annotations_v26"))
            assertTrue(database.hasTable("legacy_comments_v26"))
            assertTrue(database.hasTable("legacy_highlights_v26"))
            assertFalse(database.hasTable("annotations"))
            assertFalse(database.hasTable("comments"))
            assertFalse(database.hasTable("highlights"))
            database.seedOutbox()
            assertEquals(1, database.rowCount("user_input_outbox"))
        }

        val database = Room.inMemoryDatabaseBuilder(
            InstrumentationRegistry.getInstrumentation().targetContext,
            SabbathSchoolDatabase::class.java,
        )
            .allowMainThreadQueries()
            .build()
        try {
            database.openHelper.writableDatabase.seedVersion33UserInput()
            database.openHelper.writableDatabase.seedOutbox()
            database.userInputDao().clear()
            database.openHelper.writableDatabase.assertAllUserInputCleared()
        } finally {
            database.close()
        }
    }

    @Test
    fun `32 to 34 preserves current input while adding empty recovery and outbox tables`() {
        val databaseName = "user-input-outbox-32-to-34"
        val databasePath = databasePath(databaseName)
        lateinit var before: TableSnapshot

        migrationHelper.createDatabase(databasePath, 32).use { database ->
            database.seedCurrentUserInput()
            before = database.userInputSnapshot()
            assertEquals(2, before.rows.size)
        }

        migrationHelper.runMigrationsAndValidate(
            databasePath,
            CURRENT_DATABASE_VERSION,
            true,
            outboxMigration(),
        ).use { database ->
            assertEquals(before, database.userInputSnapshot())
            assertEquals(0, database.rowCount("user_input_outbox"))
            assertEquals(0, database.rowCount("legacy_annotations_v26"))
            assertEquals(0, database.rowCount("legacy_comments_v26"))
            assertEquals(0, database.rowCount("legacy_highlights_v26"))
        }
    }

    private fun databasePath(filename: String): String =
        InstrumentationRegistry.getInstrumentation()
            .targetContext
            .getDatabasePath(filename)
            .absolutePath

    private fun SupportSQLiteDatabase.seedVersion33UserInput() {
        seedCurrentUserInput()
        repeat(2) { offset ->
            execSQL(
                """
                INSERT INTO legacy_annotations_v26
                    (`index`, `pdfIndex`, `pageIndex`, `annotations`, `timestamp`)
                VALUES (?, ?, ?, ?, ?)
                """.trimIndent(),
                arrayOf<Any>(
                    "annotation-$offset-Б",
                    "pdf-$offset-漢字",
                    offset + 7,
                    """["annotation-$offset-naïve-Б-漢字-\"quoted\""]""",
                    BASE_TIMESTAMP + offset,
                ),
            )
            execSQL(
                """
                INSERT INTO legacy_comments_v26 (`readIndex`, `comments`, `timestamp`)
                VALUES (?, ?, ?)
                """.trimIndent(),
                arrayOf<Any>(
                    "comment-$offset-Ț",
                    """[{"id":"question-$offset","comment":"Б & <tag> — 漢字"}]""",
                    BASE_TIMESTAMP + 10 + offset,
                ),
            )
            execSQL(
                """
                INSERT INTO legacy_highlights_v26 (`readIndex`, `highlights`, `timestamp`)
                VALUES (?, ?, ?)
                """.trimIndent(),
                arrayOf<Any>(
                    "highlight-$offset-ß",
                    """{"version":1,"highlights":["a[href='#Б']","span[data-id='漢字-$offset']"]}""",
                    BASE_TIMESTAMP + 20 + offset,
                ),
            )
        }
    }

    private fun SupportSQLiteDatabase.seedCurrentUserInput() {
        repeat(2) { offset ->
            execSQL(
                """
                INSERT INTO user_input (`localId`, `id`, `documentId`, `input`, `timestamp`)
                VALUES (?, ?, ?, ?, ?)
                """.trimIndent(),
                arrayOf<Any>(
                    "local-$offset-Б",
                    "remote-$offset-漢字",
                    "document-$offset-Ț",
                    """{"inputType":"question","blockId":"block-$offset","id":"remote-$offset","timestamp":${BASE_TIMESTAMP + 30 + offset},"answer":"preserve Б & 漢字 $offset"}""",
                    BASE_TIMESTAMP + 30 + offset,
                ),
            )
        }
    }

    private fun SupportSQLiteDatabase.seedOutbox() {
        execSQL(
            """
            INSERT INTO user_input_outbox
                (`localId`, `documentId`, `input`, `revision`, `uploaded`)
            VALUES (?, ?, ?, ?, ?)
            """.trimIndent(),
            arrayOf<Any>(
                "local-0-Б",
                "document-0-Ț",
                """{"inputType":"question","blockId":"block-0","answer":"pending Б & 漢字"}""",
                BASE_TIMESTAMP + 40,
                0,
            ),
        )
    }

    private fun SupportSQLiteDatabase.userInputState(): UserInputState = UserInputState(
        current = userInputSnapshot(),
        annotations = snapshot(
            "legacy_annotations_v26",
            listOf("index", "pdfIndex", "pageIndex", "annotations", "timestamp"),
            "index",
        ),
        comments = snapshot(
            "legacy_comments_v26",
            listOf("readIndex", "comments", "timestamp"),
            "readIndex",
        ),
        highlights = snapshot(
            "legacy_highlights_v26",
            listOf("readIndex", "highlights", "timestamp"),
            "readIndex",
        ),
    )

    private fun SupportSQLiteDatabase.userInputSnapshot(): TableSnapshot = snapshot(
        "user_input",
        listOf("localId", "id", "documentId", "input", "timestamp"),
        "localId",
    )

    /** Compares every stored value as its exact SQLite byte representation, not decoded text. */
    private fun SupportSQLiteDatabase.snapshot(
        table: String,
        columns: List<String>,
        orderBy: String,
    ): TableSnapshot {
        val exactColumns = columns.joinToString { column ->
            "CASE WHEN `$column` IS NULL THEN NULL ELSE hex(CAST(`$column` AS BLOB)) END"
        }
        val rows = query("SELECT $exactColumns FROM `$table` ORDER BY `$orderBy`").use { cursor ->
            buildList {
                while (cursor.moveToNext()) {
                    add(List(cursor.columnCount) { index ->
                        if (cursor.isNull(index)) null else cursor.getString(index)
                    })
                }
            }
        }
        return TableSnapshot(rowCount(table), rows)
    }

    private fun UserInputState.assertSeedCounts() {
        assertEquals(2, current.rowCount)
        assertEquals(2, annotations.rowCount)
        assertEquals(2, comments.rowCount)
        assertEquals(2, highlights.rowCount)
    }

    private fun SupportSQLiteDatabase.assertAllUserInputCleared() {
        assertEquals(0, rowCount("user_input"))
        assertEquals(0, rowCount("user_input_outbox"))
        assertEquals(0, rowCount("legacy_annotations_v26"))
        assertEquals(0, rowCount("legacy_comments_v26"))
        assertEquals(0, rowCount("legacy_highlights_v26"))
    }

    private fun SupportSQLiteDatabase.rowCount(tableName: String): Int =
        query("SELECT COUNT(*) FROM `$tableName`").use { cursor ->
            cursor.moveToFirst()
            cursor.getInt(0)
        }

    private fun SupportSQLiteDatabase.hasTable(tableName: String): Boolean =
        query(
            "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?)",
            arrayOf(tableName),
        ).use { cursor ->
            cursor.moveToFirst()
            cursor.getInt(0) == 1
        }

    /**
     * Resolve the future production migration reflectively so this regression test compiles on
     * the affected schema-33 base and fails before any production implementation is introduced.
     */
    private fun outboxMigration(): Migration =
        Class.forName("ss.services.storage.impl.migration.UserInputOutboxMigration")
            .getField("INSTANCE")
            .get(null) as Migration

    private data class UserInputState(
        val current: TableSnapshot,
        val annotations: TableSnapshot,
        val comments: TableSnapshot,
        val highlights: TableSnapshot,
    )

    private data class TableSnapshot(
        val rowCount: Int,
        val rows: List<List<String?>>,
    )

    private companion object {
        const val CURRENT_DATABASE_VERSION = 34
        const val BASE_TIMESTAMP = 1_735_689_600_000L
    }
}

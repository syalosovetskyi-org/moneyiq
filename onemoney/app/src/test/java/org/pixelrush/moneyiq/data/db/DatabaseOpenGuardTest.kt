package org.syalosovetskyi.onemoney.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * serg/tasks#3949: відкат APK або забута міграція не мають стирати фінансові дані.
 * Раніше `fallbackToDestructiveMigration(dropAllTables = true)` мовчки дропав усі таблиці.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = android.app.Application::class)
class DatabaseOpenGuardTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "guard-test.db"

    @Before fun clean() { context.deleteDatabase(name) }
    @After fun cleanup() {
        context.deleteDatabase(name)
        File(context.filesDir, "db-snapshots").deleteRecursively()
    }

    private fun noop(from: Int, to: Int) = object : Migration(from, to) {
        override fun migrate(db: SupportSQLiteDatabase) = Unit
    }

    // ── чисте рішення ─────────────────────────────────────────────────────────

    @Test fun every_past_version_has_a_migration_path_to_current() {
        assertEquals(DB_VERSION, ALL_MIGRATIONS.maxOf { it.endVersion })
        for (v in 1 until DB_VERSION) {
            assertNotNull("no path from v$v", findMigrationPath(v, DB_VERSION, ALL_MIGRATIONS.toList()))
        }
    }

    @Test fun newer_on_disk_version_is_blocked_not_wiped() {
        val state = classifyDatabase(DB_VERSION + 1, DB_VERSION, ALL_MIGRATIONS.toList())
        assertEquals(DbOpenState.Blocked(DB_VERSION + 1, DB_VERSION, BlockReason.NEWER_THAN_APP), state)
    }

    @Test fun gap_in_migration_chain_is_blocked() {
        val withGap = listOf(noop(1, 2), noop(3, 4))
        assertEquals(
            DbOpenState.Blocked(1, 4, BlockReason.NO_MIGRATION_PATH),
            classifyDatabase(1, 4, withGap)
        )
    }

    @Test fun fresh_current_and_upgrade_are_classified() {
        val chain = listOf(noop(1, 2), noop(2, 3))
        assertEquals(DbOpenState.Fresh, classifyDatabase(null, 3, chain))
        assertEquals(DbOpenState.Fresh, classifyDatabase(0, 3, chain))
        assertEquals(DbOpenState.Current, classifyDatabase(3, 3, chain))
        assertEquals(DbOpenState.Upgrade(1, 3, null), classifyDatabase(1, 3, chain))
    }

    // ── справжній файл бази ───────────────────────────────────────────────────

    private fun createCurrentDatabaseWithAccount() {
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(*ALL_MIGRATIONS).allowMainThreadQueries().build()
        try {
            db.openHelper.writableDatabase.execSQL(
                "INSERT INTO accounts (id, name, type, balance, currency, colorHex, icon, includeInTotal, " +
                    "isDefault, sortOrder, description, createdAt, creditLimit) " +
                    "VALUES (7, 'Test', 'CASH', 123.0, 'UAH', '#000000', 'wallet', 1, 0, 0, '', 0, 0.0)"
            )
        } finally { db.close() }
    }

    private fun setOnDiskVersion(version: Int) {
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE)
            .use { it.version = version }
    }

    private fun rawAccountCount(): Int =
        SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
            db.rawQuery("SELECT COUNT(*) FROM accounts WHERE id = 7", null).use { it.moveToFirst(); it.getInt(0) }
        }

    @Test fun apk_rollback_keeps_all_rows() {
        createCurrentDatabaseWithAccount()
        setOnDiskVersion(DB_VERSION + 1)   // «база від новішої збірки»

        val state = DatabaseOpenGuard.inspect(context, name)
        assertTrue(state is DbOpenState.Blocked)

        // Той самий будівник, що й у проді (Hilt/віджет): без destructive fallback Room кидає.
        val db = buildAppDatabase(context, name)
        try {
            assertThrows(RuntimeException::class.java) { db.openHelper.writableDatabase }
        } finally { db.close() }

        assertEquals("rows must survive a downgrade", 1, rawAccountCount())
    }

    @Test fun forgotten_migration_keeps_all_rows() {
        createCurrentDatabaseWithAccount()
        setOnDiskVersion(DB_VERSION - 1)
        val withoutLast = ALL_MIGRATIONS.filter { it.endVersion != DB_VERSION }

        assertEquals(
            DbOpenState.Blocked(DB_VERSION - 1, DB_VERSION, BlockReason.NO_MIGRATION_PATH),
            DatabaseOpenGuard.inspect(context, name, migrations = withoutLast)
        )
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name)
            .addMigrations(*withoutLast.toTypedArray()).build()
        try {
            assertThrows(RuntimeException::class.java) { db.openHelper.writableDatabase }
        } finally { db.close() }

        assertEquals("rows must survive a missing migration", 1, rawAccountCount())
    }

    @Test fun snapshot_is_taken_before_migration() {
        createCurrentDatabaseWithAccount()
        setOnDiskVersion(DB_VERSION - 1)
        val before = context.getDatabasePath(name).readBytes()

        val state = DatabaseOpenGuard.inspect(context, name, now = 42L)
        assertTrue(state is DbOpenState.Upgrade)
        val snapshot = (state as DbOpenState.Upgrade).snapshot
        assertNotNull(snapshot)
        assertArrayEquals(before, snapshot!!.readBytes())

        assertTrue(snapshot.path.startsWith(File(context.filesDir, "db-snapshots").path))
    }

    private fun snapshotFile(name: String, modified: Long): File =
        File(context.filesDir, "db-snapshots/$name").apply {
            parentFile!!.mkdirs(); writeText("money"); setLastModified(modified)
            File("$path-wal").apply { writeText("wal"); setLastModified(modified) }
        }

    @Test fun only_latest_fresh_snapshot_is_kept() {
        val now = 1_000_000_000_000L
        val newest = snapshotFile("onemoney-v33-3.db", now - 60_000)
        val older = snapshotFile("onemoney-v32-2.db", now - 120_000)

        assertTrue(DatabaseOpenGuard.pruneExpiredSnapshots(context, now))
        assertTrue(newest.exists())
        assertTrue("older snapshot removed", !older.exists() && !File("${older.path}-wal").exists())
    }

    @Test fun snapshot_older_than_max_age_is_removed() {
        val now = 1_000_000_000_000L
        val stale = snapshotFile("onemoney-v33-3.db", now - DatabaseOpenGuard.SNAPSHOT_MAX_AGE_MS - 1)

        assertTrue(DatabaseOpenGuard.pruneExpiredSnapshots(context, now))
        assertTrue(!stale.exists() && !File("${stale.path}-wal").exists())
    }

    @Test fun delete_snapshots_removes_everything() {
        val snap = snapshotFile("onemoney-v33-3.db", System.currentTimeMillis())
        assertTrue(DatabaseOpenGuard.deleteSnapshots(context))
        assertTrue(!snap.exists() && !snap.parentFile!!.exists())
        assertTrue("no dir is fine", DatabaseOpenGuard.deleteSnapshots(context))
    }

    @Test fun raw_export_contains_database_file() {
        createCurrentDatabaseWithAccount()
        val out = java.io.ByteArrayOutputStream()
        DatabaseOpenGuard.exportRawDatabase(context, out, name)
        val entries = mutableListOf<String>()
        java.util.zip.ZipInputStream(out.toByteArray().inputStream()).use { zip ->
            while (true) { entries += (zip.nextEntry ?: break).name }
        }
        assertTrue(entries.toString(), name in entries)
    }
}

package org.syalosovetskyi.onemoney.data.db

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.room.migration.Migration
import org.syalosovetskyi.onemoney.CrashReporter
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

const val DB_NAME = "onemoney.db"

/**
 * Що знайшли на диску до того, як Room відкриє базу (serg/tasks#3949).
 *
 * Раніше стояв `fallbackToDestructiveMigration(dropAllTables = true)`: відкат APK на
 * стару збірку або забута `MIGRATION_N_N+1` мовчки стирали рахунки й усю історію.
 * Тепер такий випадок — [Blocked]: базу не чіпаємо, показуємо екран з поясненням і
 * експортом копії файлів бази.
 */
sealed interface DbOpenState {
    /** Файлу бази ще немає (перший запуск) — Room створить її з нуля. */
    data object Fresh : DbOpenState

    /** Версія на диску збігається з версією застосунку. */
    data object Current : DbOpenState

    /** Room виконає міграції [from]→[to]; перед цим знято копію файлів бази. */
    data class Upgrade(val from: Int, val to: Int, val snapshot: File?) : DbOpenState

    /** Відкривати базу не можна: немає шляху міграції. Дані на диску цілі. */
    data class Blocked(val onDisk: Int, val supported: Int, val reason: BlockReason) : DbOpenState

    /**
     * Не змогли прочитати версію (файл пошкоджений/заблокований). Room відкриє базу
     * сам і, якщо шляху міграції немає, впаде — але без стирання даних.
     */
    data class Unreadable(val failure: Throwable) : DbOpenState
}

enum class BlockReason {
    /** База створена новішою версією застосунку (відкат APK). */
    NEWER_THAN_APP,
    /** Версія старіша, але в ланцюжку міграцій є розрив (забута міграція). */
    NO_MIGRATION_PATH
}

/** Шлях міграцій так само, як шукає його Room; null — шляху немає. */
internal fun findMigrationPath(from: Int, to: Int, migrations: List<Migration>): List<Migration>? {
    if (from == to) return emptyList()
    val upgrade = to > from
    val path = mutableListOf<Migration>()
    var current = from
    while (if (upgrade) current < to else current > to) {
        val next = migrations
            .filter { it.startVersion == current }
            .filter { if (upgrade) it.endVersion in (current + 1)..to else it.endVersion in to until current }
            .let { candidates ->
                if (upgrade) candidates.maxByOrNull { it.endVersion } else candidates.minByOrNull { it.endVersion }
            } ?: return null
        path += next
        current = next.endVersion
    }
    return path
}

/** Чисте рішення без IO — його й перевіряють тести. */
internal fun classifyDatabase(onDiskVersion: Int?, target: Int, migrations: List<Migration>): DbOpenState =
    when {
        // 0 — файл є, але Room ще не створив схему: це той самий перший запуск.
        onDiskVersion == null || onDiskVersion == 0 -> DbOpenState.Fresh
        onDiskVersion == target -> DbOpenState.Current
        findMigrationPath(onDiskVersion, target, migrations) == null -> DbOpenState.Blocked(
            onDisk = onDiskVersion,
            supported = target,
            reason = if (onDiskVersion > target) BlockReason.NEWER_THAN_APP else BlockReason.NO_MIGRATION_PATH
        )
        else -> DbOpenState.Upgrade(onDiskVersion, target, snapshot = null)
    }

object DatabaseOpenGuard {
    private const val TAG = "DatabaseOpenGuard"
    private const val SNAPSHOT_DIR = "db-snapshots"
    /** Знімок потрібен, лише поки мігровану базу не перевірено життям: останній і не довше тижня. */
    private const val KEEP_SNAPSHOTS = 1
    internal const val SNAPSHOT_MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000
    private val COMPANION_SUFFIXES = listOf("", "-wal", "-shm", "-journal")

    @Volatile private var cached: DbOpenState? = null

    /**
     * Стан бази для цього процесу. Рахується один раз і ДО першого відкриття Room:
     * виклик стоїть у [buildAppDatabase], тож знімок перед міграцією встигає завжди.
     */
    fun state(context: Context): DbOpenState =
        cached ?: synchronized(this) {
            cached ?: inspect(context.applicationContext, DB_NAME).also { cached = it }
        }

    internal fun inspect(
        context: Context,
        name: String,
        target: Int = DB_VERSION,
        migrations: List<Migration> = ALL_MIGRATIONS.toList(),
        now: Long = System.currentTimeMillis()
    ): DbOpenState {
        val file = context.getDatabasePath(name)
        val onDisk = if (!file.exists()) null else try {
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { it.version }
        } catch (failure: Exception) {
            CrashReporter.warning(TAG, "Could not read on-disk version of $name; Room will open it as is", failure)
            return DbOpenState.Unreadable(failure)
        }
        return when (val verdict = classifyDatabase(onDisk, target, migrations)) {
            is DbOpenState.Upgrade -> verdict.copy(snapshot = snapshot(context, name, verdict.from, now))
            is DbOpenState.Blocked -> verdict.also {
                CrashReporter.error(
                    TAG, "Database $name is blocked, data left untouched",
                    IllegalStateException("on-disk v${it.onDisk}, app supports v${it.supported}: ${it.reason}")
                )
            }
            else -> verdict
        }
    }

    /**
     * Копія файлів бази перед міграцією: якщо міграція зіпсує дані, є з чого підняти.
     * Невдача копії не зупиняє міграцію (без копії — як було до #3949), але видна в GlitchTip.
     */
    private fun snapshot(context: Context, name: String, fromVersion: Int, now: Long): File? = try {
        val dir = File(context.filesDir, SNAPSHOT_DIR).apply { mkdirs() }
        val base = "${name.removeSuffix(".db")}-v$fromVersion-$now.db"
        val source = context.getDatabasePath(name)
        COMPANION_SUFFIXES.forEach { suffix ->
            val part = File(source.path + suffix)
            if (part.exists()) part.copyTo(File(dir, base + suffix), overwrite = true)
        }
        val snapshot = File(dir, base)
        pruneSnapshots(dir, now)
        snapshot
    } catch (failure: Exception) {
        CrashReporter.warning(TAG, "Pre-migration snapshot of $name v$fromVersion failed; migrating without it", failure)
        null
    }

    /**
     * Лишає тільки найновіший знімок і лише молодший за [SNAPSHOT_MAX_AGE_MS]: у знімках
     * повна копія фінансових даних, тримати їх довше, ніж треба для відкату міграції, не можна.
     * Повертає false, якщо якийсь файл не вдалося видалити (причина — у CrashReporter).
     */
    internal fun pruneSnapshots(dir: File, now: Long): Boolean {
        val mains = dir.listFiles { f -> f.name.endsWith(".db") }
            ?.sortedByDescending { it.lastModified() } ?: return true
        var ok = true
        mains.forEachIndexed { index, main ->
            if (index >= KEEP_SNAPSHOTS || now - main.lastModified() > SNAPSHOT_MAX_AGE_MS) {
                ok = deleteSnapshotSet(main) && ok
            }
        }
        return ok
    }

    private fun deleteSnapshotSet(main: File): Boolean {
        var ok = true
        COMPANION_SUFFIXES.forEach { suffix ->
            val part = File(main.path + suffix)
            if (part.exists() && !part.delete()) {
                ok = false
                CrashReporter.warning(TAG, "Could not delete database snapshot", IllegalStateException(part.name))
            }
        }
        return ok
    }

    /** Після успішного старту: прибрати знімки, що відслужили (останній, ≤ 7 днів, лишається). */
    fun pruneExpiredSnapshots(context: Context, now: Long = System.currentTimeMillis()): Boolean =
        pruneSnapshots(File(context.filesDir, SNAPSHOT_DIR), now)

    /**
     * «Видалити всі дані / всі операції»: знімки бази теж містять ці дані й мають зникнути.
     * false — щось лишилось на диску; викликач показує це користувачу.
     */
    fun deleteSnapshots(context: Context): Boolean = deleteSnapshotsIn(File(context.filesDir, SNAPSHOT_DIR))

    internal fun deleteSnapshotsIn(dir: File): Boolean {
        if (!dir.exists()) return true
        val ok = dir.deleteRecursively()
        if (!ok) {
            CrashReporter.warning(TAG, "Could not delete database snapshots", IllegalStateException(dir.path))
        }
        return ok
    }

    /**
     * Сирі файли бази (основний + WAL) у zip — для екрана «базу не відкрито».
     * Room базу не відкриває, тож копія консистентна.
     */
    fun exportRawDatabase(context: Context, out: OutputStream, name: String = DB_NAME) {
        val source = context.getDatabasePath(name)
        ZipOutputStream(out).use { zip ->
            COMPANION_SUFFIXES.forEach { suffix ->
                val part = File(source.path + suffix)
                if (part.exists()) {
                    zip.putNextEntry(ZipEntry(part.name))
                    part.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        }
    }
}

/**
 * Єдине місце, де будується Room для `onemoney.db` (Hilt і віджети).
 * Без `fallbackToDestructiveMigration*`: за відсутності шляху міграції Room кидає
 * IllegalStateException і НЕ стирає таблиці.
 */
fun buildAppDatabase(context: Context, name: String = DB_NAME): AppDatabase {
    val app = context.applicationContext
    if (name == DB_NAME) DatabaseOpenGuard.state(app)
    return Room.databaseBuilder(app, AppDatabase::class.java, name)
        .addMigrations(*ALL_MIGRATIONS)
        .build()
}

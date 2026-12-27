package pl.lunatracker.app.history

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction
import java.io.File
import java.util.concurrent.Executors
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import pl.lunatracker.app.protocol.Fix

internal data class HistoryState(
    val enabled: Boolean = false,
    val revision: Long = 0,
    val active: RouteSummary? = null,
    val writeFailed: Boolean = false,
    val preferenceFailed: Boolean = false,
) {
    // Refresh the list only at route boundaries. New fixes update just the active row.
    fun withRoute(route: RouteSummary?) = copy(active = route,
        revision = if (active?.id == route?.id) revision else revision + 1)
}

/** One queue for the service and UI. No database access on the USB or UI thread. */
internal class RouteHistory private constructor(app: Context) {
    private val worker = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    // A device-local opt-in, like the database. Disabling does not require writing a
    // replacement preferences file (important when running out of storage).
    private val consent by lazy { File(app.noBackupFilesDir, "save-routes") }
    private val updates = MutableStateFlow(HistoryState())
    val state = updates.asStateFlow()
    private val database by lazy { RouteDatabase(app) }
    private val recorder = RouteRecorder { route, fix -> database.append(route, fix) }

    init {
        worker.executor.execute {
            updates.value = try {
                HistoryState(enabled = consent.isFile)
            } catch (_: RuntimeException) {
                HistoryState(preferenceFailed = true)
            }
        }
    }

    fun setEnabled(enabled: Boolean) = worker.executor.execute {
        val prior = state.value
        if (enabled == prior.enabled && !prior.preferenceFailed) return@execute
        recorder.finish()
        val saved = try {
            if (enabled) consent.createNewFile() || consent.isFile else consent.delete() || !consent.exists()
        } catch (_: Exception) {
            false
        }
        updates.value = prior.withRoute(null).copy(enabled = enabled && saved,
            writeFailed = false, preferenceFailed = !saved)
    }

    fun record(fix: Fix) = worker.executor.execute {
        if (!state.value.enabled) return@execute
        try {
            recorder.record(fix)
            updates.value = state.value.withRoute(recorder.current).copy(writeFailed = false)
        } catch (_: RuntimeException) {
            // In particular, running out of disk space must not take down live reception.
            recorder.finish()
            updates.value = state.value.withRoute(null).copy(writeFailed = true)
        }
    }

    fun finish() = worker.executor.execute {
        recorder.finish()
        updates.value = state.value.withRoute(null)
    }

    suspend fun delete(id: Long) = withContext(worker) {
        database.writableDatabase.delete("routes", "id = ?", arrayOf(id.toString()))
        if (id == recorder.current?.id) recorder.finish()
        updates.value = state.value.copy(revision = state.value.revision + 1, active = recorder.current)
    }

    suspend fun routes(): List<RouteSummary> = withContext(worker) {
        database.readableDatabase.rawQuery(
            "SELECT id, start_ms, end_ms, meters, samples FROM routes ORDER BY start_ms DESC, id DESC", null,
        ).use { cursor ->
            buildList {
                while (cursor.moveToNext()) add(RouteSummary(cursor.getLong(0), cursor.getLong(1),
                    cursor.getLong(2), cursor.getDouble(3), cursor.getInt(4)))
            }
        }
    }

    // Indexed lookups instead of scanning the entire walk for each visible thumbnail.
    suspend fun sketch(route: RouteSummary) = withContext(worker) {
        val stride = (route.count - 1) / 128 + 1
        val samples = (1 until route.count step stride).toList() + route.count
        val placeholders = samples.joinToString(",") { "?" }
        database.readableDatabase.rawQuery(
            "SELECT lat, lon FROM points WHERE route = ? AND seq IN ($placeholders) ORDER BY seq",
            arrayOf(route.id.toString(), *samples.map { it.toString() }.toTypedArray()),
        ).use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getDouble(0) to cursor.getDouble(1)) }
        }
    }

    suspend fun points(route: RouteSummary, trace: RouteTrace) = withContext(worker) {
        check(trace.id == route.id)
        // Yield between batches to let pending fixes, deletes and opt-out through.
        // A cancelled load can resume from the last contiguous sequence number.
        while (trace.count < route.count) {
            val end = trace.count + minOf(2048, route.count - trace.count)
            database.readableDatabase.rawQuery(
                "SELECT seq, lat, lon FROM points WHERE route = ? AND seq > ? AND seq <= ? ORDER BY seq",
                arrayOf(route.id.toString(), trace.count.toString(), end.toString()),
            ).use { cursor ->
                while (cursor.moveToNext()) trace.append(cursor.getInt(0), cursor.getDouble(1) to cursor.getDouble(2))
            }
            check(trace.count == end)
            if (end < route.count) yield()
        }
        check(trace.count > 0)
        trace.snapshot()
    }

    companion object {
        private var instance: RouteHistory? = null
        @Synchronized fun get(context: Context): RouteHistory =
            instance ?: RouteHistory(context.applicationContext).also { instance = it }
    }
}

private class RouteDatabase(app: Context) : SQLiteOpenHelper(
    app, File(app.noBackupFilesDir, "routes.db").absolutePath, null, 1,
    // Android's default corruption handler deletes the database. Walks have no backup.
    { throw SQLiteDatabaseCorruptException("Cannot read route history") },
) {
    override fun onConfigure(db: SQLiteDatabase) = db.setForeignKeyConstraintsEnabled(true)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE routes (id INTEGER PRIMARY KEY AUTOINCREMENT, start_ms INTEGER NOT NULL,
            end_ms INTEGER NOT NULL, meters REAL NOT NULL, samples INTEGER NOT NULL)""")
        db.execSQL("""CREATE TABLE points (route INTEGER NOT NULL REFERENCES routes(id) ON DELETE CASCADE,
            seq INTEGER NOT NULL, time_ms INTEGER NOT NULL, lat REAL NOT NULL, lon REAL NOT NULL,
            PRIMARY KEY (route, seq)) WITHOUT ROWID""")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = error("Unknown history schema")

    fun append(route: RouteSummary, fix: Fix): Long = writableDatabase.transaction {
        val values = ContentValues().apply {
            put("start_ms", route.startMs)
            put("end_ms", route.endMs)
            put("meters", route.meters)
            put("samples", route.count)
        }
        val id = if (route.id == 0L) insertOrThrow("routes", null, values) else {
            check(update("routes", values, "id = ?", arrayOf(route.id.toString())) == 1)
            route.id
        }
        execSQL("INSERT INTO points (route, seq, time_ms, lat, lon) VALUES (?, ?, ?, ?, ?)",
            arrayOf<Any>(id, route.count, fix.unixMs, fix.lat, fix.lon))
        id
    }
}

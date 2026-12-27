package dev.warden.data

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/** One app's bytes on one day ([day] = [LocalDate.toEpochDay], so moving to another time zone can't shift it). */
@Entity(tableName = "usage_days", primaryKeys = ["day", "uid"])
data class UsageDay(val day: Long, val uid: Int, val wifiUp: Long, val wifiDown: Long, val mobileUp: Long, val mobileDown: Long)

@Dao
interface UsageDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(rows: List<UsageDay>)

    @Query(
        """SELECT 0 AS day, uid, SUM(wifiUp) AS wifiUp, SUM(wifiDown) AS wifiDown, SUM(mobileUp) AS mobileUp,
           SUM(mobileDown) AS mobileDown FROM usage_days WHERE day >= :from AND day < :to GROUP BY uid""",
    )
    suspend fun apps(from: Long, to: Long): List<UsageDay>

    @Query("SELECT DISTINCT uid FROM usage_days")
    suspend fun uids(): List<Int>

    @Query("UPDATE usage_days SET uid = :to WHERE uid = :from AND day < :before")
    suspend fun setUid(from: Int, to: Int, before: Long)

    @Query(
        """INSERT OR REPLACE INTO usage_days (day, uid, wifiUp, wifiDown, mobileUp, mobileDown)
           SELECT day, :to, SUM(wifiUp), SUM(wifiDown), SUM(mobileUp), SUM(mobileDown) FROM usage_days
           WHERE uid IN (:from, :to) GROUP BY day""",
    )
    suspend fun addTo(from: Int, to: Int)

    @Query("DELETE FROM usage_days WHERE uid = :uid")
    suspend fun delete(uid: Int)

    /** Like [ConnectionDao.move], but a day both UIDs have is added up: nothing is ever lost here. */
    @Transaction
    suspend fun move(moves: Map<Int, Int>, before: Map<Int, Long>) {
        moves.keys.forEachIndexed { i, from -> setUid(from, Int.MIN_VALUE + i, before[from] ?: Long.MAX_VALUE) }
        moves.values.forEachIndexed { i, to ->
            addTo(Int.MIN_VALUE + i, to)
            delete(Int.MIN_VALUE + i)
        }
    }

    @Query("SELECT COALESCE(SUM(wifiUp + wifiDown + mobileUp + mobileDown), 0) FROM usage_days WHERE day >= :from AND day < :to")
    suspend fun total(from: Long, to: Long): Long

    @Query(
        """SELECT day, SUM(wifiUp + wifiDown + mobileUp + mobileDown) AS bytes FROM usage_days
           WHERE day >= :from AND day < :to GROUP BY day""",
    )
    suspend fun daily(from: Long, to: Long): List<DayBytes>

    @Query("DELETE FROM usage_days")
    suspend fun clear()
}

data class DayBytes(val day: Long, val bytes: Long)

// Its own file, not warden.db: that one is rebuilt on schema changes, and this must survive for years.
@Database(entities = [UsageDay::class], version = 2, exportSchema = false)
abstract class UsageDb : RoomDatabase() {
    abstract fun days(): UsageDao
}

/** Version 1 keyed days by local midnight in millis, which stopped matching after a time zone change. */
private val EPOCH_DAYS = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        val old = mutableListOf<Long>()
        db.query("SELECT DISTINCT day FROM usage_days").use { while (it.moveToNext()) old += it.getLong(0) }
        old.forEach { db.execSQL("UPDATE OR REPLACE usage_days SET day = ? WHERE day = ?", arrayOf<Any>(UsageStore.nearestDay(it), it)) }
    }
}

/**
 * Android drops its per-app data counters after a few months, so every finished day is copied here and
 * kept for good, back to the day Warden was installed. Needs Usage access, like [SystemUsage].
 */
object UsageStore {
    private val started = AtomicBoolean()
    private val lock = Mutex()
    private lateinit var dao: UsageDao
    private lateinit var prefs: SharedPreferences

    private var installedAt = 0L

    /** Midnight of the day Warden was installed: the start of "All". */
    val installDay get() = dayStart(installedAt)

    /** Midnight of the first day kept here: the install day, or the day [clear] was last used. Older days are Android's to answer. */
    val keptSince get() = maxOf(installDay, startOf(prefs.getLong(KEY_CLEARED, 0)))

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun init(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        dao = Room.databaseBuilder(app, UsageDb::class.java, "usage.db").addMigrations(EPOCH_DAYS).build().days()
        prefs = app.getSharedPreferences("usage_store", Context.MODE_PRIVATE)
        prefs.getLong(KEY_SYNCED_MS, 0).takeIf { it > 0 }?.let {
            prefs.edit().putLong(KEY_SYNCED, nearestDay(it)).remove(KEY_SYNCED_MS).apply()
        }
        installedAt = app.packageManager.getPackageInfo(app.packageName, 0).firstInstallTime
        // ponytail: an in-process loop, not WorkManager; the VPN keeps the process alive and every start syncs too.
        scope.launch {
            while (true) {
                sync(app)
                delay(SYNC_EVERY_MS)
            }
        }
    }

    /** Deletes every saved day and starts again from today; days Android still remembers aren't copied back. */
    fun clear() {
        scope.launch {
            lock.withLock {
                runCatching {
                    dao.clear()
                    val today = epochDay(System.currentTimeMillis())
                    prefs.edit().putLong(KEY_CLEARED, today).putLong(KEY_SYNCED, today).apply()
                }.onFailure { Log.w("WardenUsage", "clear failed", it) }
            }
        }
    }

    /**
     * Copies every finished day not stored yet. Returns the midnight where stored days end; Android's own
     * counters answer from there. A failed read or write stops it, and the next sync retries the same day.
     */
    suspend fun sync(context: Context): Long {
        if (!started.get()) return 0
        return lock.withLock {
            val today = epochDay(System.currentTimeMillis())
            var day = maxOf(prefs.getLong(KEY_SYNCED, 0), epochDay(installDay))
            if (SystemUsage.hasAccess(context)) {
                runCatching {
                    while (day < today) {
                        // Keep retrying a day Android can't read, until it's old enough that Android may drop it.
                        val strict = today - day < RETRY_DAYS
                        val rows = SystemUsage.live(context, startOf(day), startOf(day + 1), strict)
                            .map { UsageDay(day, it.uid, it.wifiUp, it.wifiDown, it.mobileUp, it.mobileDown) }
                        if (rows.isNotEmpty()) dao.insert(rows)
                        day++
                        prefs.edit().putLong(KEY_SYNCED, day).apply()
                    }
                }.onFailure {
                    if (it is CancellationException) throw it
                    Log.w("WardenUsage", "sync stopped at day $day", it)
                }
            }
            startOf(minOf(day, today)) // flying west can put the last stored day ahead of today
        }
    }

    internal suspend fun apps(from: Long, to: Long): List<AppUsage> =
        dao.apps(firstDay(from), firstDay(to)).map { AppUsage(it.uid, it.wifiUp, it.wifiDown, it.mobileUp, it.mobileDown) }

    internal suspend fun uids(): List<Int> = dao.uids()

    /** Days follow their apps to new UIDs, up to the time in [before] if another app has the old one since. */
    internal suspend fun move(moves: Map<Int, Int>, before: Map<Int, Long>) =
        lock.withLock { dao.move(moves, before.mapValues { epochDay(it.value) }) }

    internal suspend fun total(from: Long, to: Long): Long = dao.total(firstDay(from), firstDay(to))

    /** Local midnight → bytes. */
    internal suspend fun daily(from: Long, to: Long): Map<Long, Long> =
        dao.daily(firstDay(from), firstDay(to)).associate { startOf(it.day) to it.bytes }

    private fun epochDay(time: Long): Long = Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()).toLocalDate().toEpochDay()

    internal fun startOf(day: Long): Long = LocalDate.ofEpochDay(day).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    /** The first day whose midnight is at or after [time]. */
    internal fun firstDay(time: Long): Long = epochDay(time).let { if (startOf(it) < time) it + 1 else it }

    /** The day a midnight stood for, even if it was midnight in another time zone. */
    internal fun nearestDay(midnight: Long): Long = epochDay(midnight + HALF_DAY_MS)

    fun dayStart(time: Long): Long = startOf(epochDay(time))

    fun nextDay(day: Long): Long = startOf(epochDay(day) + 1)

    private const val KEY_SYNCED = "synced_until_day" // epoch day, exclusive
    private const val KEY_SYNCED_MS = "synced_until" // the same as millis, from version 1
    private const val KEY_CLEARED = "cleared_day" // epoch day
    private const val RETRY_DAYS = 31
    private const val HALF_DAY_MS = 12 * 3_600_000L
    private const val SYNC_EVERY_MS = 6 * 3_600_000L
}

package dev.warden.data

import android.content.Context
import android.content.SharedPreferences
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.Calendar
import java.util.concurrent.atomic.AtomicBoolean

/** One app's bytes on one day ([day] = local midnight). */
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

    @Query("SELECT COALESCE(SUM(wifiUp + wifiDown + mobileUp + mobileDown), 0) FROM usage_days WHERE day >= :from AND day < :to")
    suspend fun total(from: Long, to: Long): Long

    @Query(
        """SELECT day, SUM(wifiUp + wifiDown + mobileUp + mobileDown) AS bytes FROM usage_days
           WHERE day >= :from AND day < :to GROUP BY day""",
    )
    suspend fun daily(from: Long, to: Long): List<DayBytes>
}

data class DayBytes(val day: Long, val bytes: Long)

// Its own file, not warden.db: that one is rebuilt on schema changes, and this must survive for years.
@Database(entities = [UsageDay::class], version = 1, exportSchema = false)
abstract class UsageDb : RoomDatabase() {
    abstract fun days(): UsageDao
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

    /** Midnight of the day Warden was installed: the start of "All". */
    var installDay = 0L
        private set

    fun init(context: Context) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        dao = Room.databaseBuilder(app, UsageDb::class.java, "usage.db").build().days()
        prefs = app.getSharedPreferences("usage_store", Context.MODE_PRIVATE)
        installDay = dayStart(app.packageManager.getPackageInfo(app.packageName, 0).firstInstallTime)
        // ponytail: an in-process loop, not WorkManager; the VPN keeps the process alive and every start syncs too.
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            while (true) {
                runCatching { sync(app) }
                delay(SYNC_EVERY_MS)
            }
        }
    }

    /** Copies every finished day not stored yet. Returns where stored days end (exclusive), 0 if none. */
    suspend fun sync(context: Context): Long {
        if (!started.get()) return 0
        return lock.withLock {
            var day = maxOf(prefs.getLong(KEY_SYNCED, 0), installDay)
            if (!SystemUsage.hasAccess(context)) return@withLock prefs.getLong(KEY_SYNCED, 0)
            val today = dayStart(System.currentTimeMillis())
            while (day < today) {
                val next = nextDay(day)
                val rows = SystemUsage.live(context, day, next).map { UsageDay(day, it.uid, it.wifiUp, it.wifiDown, it.mobileUp, it.mobileDown) }
                if (rows.isNotEmpty()) dao.insert(rows)
                prefs.edit().putLong(KEY_SYNCED, next).apply()
                day = next
            }
            day
        }
    }

    internal suspend fun apps(from: Long, to: Long): List<AppUsage> =
        dao.apps(from, to).map { AppUsage(it.uid, it.wifiUp, it.wifiDown, it.mobileUp, it.mobileDown) }

    internal suspend fun total(from: Long, to: Long): Long = dao.total(from, to)

    internal suspend fun daily(from: Long, to: Long): Map<Long, Long> = dao.daily(from, to).associate { it.day to it.bytes }

    fun dayStart(time: Long): Long = Calendar.getInstance().apply {
        timeInMillis = time
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    fun nextDay(day: Long): Long = Calendar.getInstance().apply {
        timeInMillis = day
        add(Calendar.DAY_OF_MONTH, 1)
    }.timeInMillis

    private const val KEY_SYNCED = "synced_until"
    private const val SYNC_EVERY_MS = 6 * 3_600_000L
}

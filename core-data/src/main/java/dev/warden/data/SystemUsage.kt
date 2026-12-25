package dev.warden.data

import android.app.AppOpsManager
import android.app.usage.NetworkStats
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.os.Process
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** One app's bytes over a period, split by network. */
data class AppUsage(val uid: Int, val wifiUp: Long, val wifiDown: Long, val mobileUp: Long, val mobileDown: Long) {
    val up get() = wifiUp + mobileUp
    val down get() = wifiDown + mobileDown
    val wifi get() = wifiUp + wifiDown
    val mobile get() = mobileUp + mobileDown
}

/**
 * When the app that has [uid] now was installed (the first of them, for a shared UID): anything older under
 * that UID was another app's. Null if there's no such app, or the phone's clock was plainly wrong then.
 */
internal fun installedAt(context: Context, uid: Int): Long? = runCatching {
    val pm = context.packageManager
    pm.getPackagesForUid(uid)?.minOf { pm.getPackageInfo(it, 0).firstInstallTime }
}.getOrNull()?.takeIf { uid >= Process.FIRST_APPLICATION_UID && it <= System.currentTimeMillis() }

/**
 * Android's own per-app data counters (NetworkStatsManager), the same numbers as Settings > Data usage.
 * They're kept by the system whether or not Warden is running. Reading them needs Usage access,
 * which the user grants in system settings. Nothing leaves the phone.
 */
object SystemUsage {
    fun hasAccess(context: Context): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java)
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        } else {
            @Suppress("DEPRECATION")
            ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName)
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /**
     * Bytes per app between [start] and [end]. System UIDs (below 10000) are merged into one "Android
     * system" row; removed apps, tethering and Warden itself (its tunnel overhead) are left out.
     * Ranges reaching further back than Android reliably keeps are read from [UsageStore] by whole day, plus
     * whatever Android still has from before Warden was installed (without it a year could be less than a month).
     */
    suspend fun apps(context: Context, start: Long, end: Long): List<AppUsage> {
        val split = storedUntil(context, start)
        if (split <= start) return live(context, start, end)
        val installed = UsageStore.installDay
        val before = if (start < installed) live(context, start, minOf(end, installed)) else emptyList()
        val since = if (end > split) live(context, split, end) else emptyList()
        val parts = before + UsageStore.apps(context, start, minOf(end, split)) + since
        return parts.groupBy { it.uid }.map { (uid, a) ->
            AppUsage(uid, a.sumOf { it.wifiUp }, a.sumOf { it.wifiDown }, a.sumOf { it.mobileUp }, a.sumOf { it.mobileDown })
        }
    }

    /** Bytes per day (local midnight → bytes) from [from] up to [to], for the calendar. Today comes live. */
    suspend fun daily(context: Context, from: Long, to: Long): Map<Long, Long> {
        val split = UsageStore.sync(context)
        val days = if (split > from) UsageStore.daily(from, minOf(to, split)) else emptyMap()
        val today = UsageStore.dayStart(System.currentTimeMillis())
        if (today !in from until to) return days
        return days + (today to live(context, today, System.currentTimeMillis()).sumOf { it.up + it.down })
    }

    /** Where [UsageStore]'s days end, when [start] is old enough to need them; else 0. */
    private suspend fun storedUntil(context: Context, start: Long): Long =
        if (start < System.currentTimeMillis() - LIVE_MS) UsageStore.sync(context) else 0

    /** Android's own counters only. A network that can't be read counts as zero, or throws when [strict]. */
    internal suspend fun live(
        context: Context,
        start: Long,
        end: Long,
        strict: Boolean = false,
    ): List<AppUsage> = withContext(Dispatchers.IO) {
        val nsm = context.getSystemService(NetworkStatsManager::class.java)
        val sums = HashMap<Int, LongArray>()
        NETWORKS.forEachIndexed { i, type ->
            // ponytail: a null subscriber covers mobile on Android 10+; older phones may report no mobile data.
            val stats = runCatching { nsm.querySummary(type, null, start, end) }
                .getOrElse { if (strict) throw it else null } ?: return@forEachIndexed
            try {
                val b = NetworkStats.Bucket()
                while (stats.hasNextBucket()) {
                    stats.getNextBucket(b)
                    if (b.uid < 0 || b.uid == Process.myUid()) continue
                    val uid = if (b.uid < Process.FIRST_APPLICATION_UID) Process.SYSTEM_UID else b.uid
                    val a = sums.getOrPut(uid) { LongArray(4) }
                    a[i * 2] += b.txBytes
                    a[i * 2 + 1] += b.rxBytes
                }
            } finally {
                stats.close()
            }
        }
        sums.map { (uid, a) -> AppUsage(uid, a[0], a[1], a[2], a[3]) }.filter { it.up + it.down > 0 }
    }

    /** Whole-device bytes in [buckets] equal slices from [start] to [end], oldest first. */
    suspend fun traffic(
        context: Context,
        start: Long,
        buckets: Int,
        end: Long = System.currentTimeMillis(),
    ): List<Long> = withContext(Dispatchers.IO) {
        val nsm = context.getSystemService(NetworkStatsManager::class.java)
        val step = (end - start) / buckets + 1
        // Stored days have no hours, so slices shorter than a day always ask Android (zero if it forgot).
        val split = if (step >= DAY_MS) storedUntil(context, start) else 0
        val installed = UsageStore.installDay
        fun device(from: Long, to: Long) = NETWORKS.sumOf { type ->
            runCatching { nsm.querySummaryForDevice(type, null, from, to).let { it.txBytes + it.rxBytes } }.getOrDefault(0L)
        }
        // ponytail: the system keeps ~2h buckets for recent data, so hourly columns come out lumpy; fine for a shape.
        List(buckets) { i ->
            val from = start + i * step
            val to = from + step
            when {
                from >= split -> device(from, to)
                // Stored days count in the bucket their midnight falls in.
                else -> UsageStore.total(from, minOf(to, split)) +
                    (if (from < installed) device(from, minOf(to, installed)) else 0L) +
                    (if (to > split) device(split, to) else 0L)
            }
        }
    }

    /** Android reliably keeps at least this much; older ranges come from [UsageStore]. */
    private const val DAY_MS = 24L * 3_600_000
    private const val LIVE_MS = 32 * DAY_MS

    @Suppress("DEPRECATION") // TYPE_* is still what NetworkStatsManager takes.
    private val NETWORKS = listOf(ConnectivityManager.TYPE_WIFI, ConnectivityManager.TYPE_MOBILE)
}

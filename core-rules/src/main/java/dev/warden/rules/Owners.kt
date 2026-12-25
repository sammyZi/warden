package dev.warden.rules

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Process
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** The app under [uid] was installed, updated or removed. */
class PackageChange(val uid: Int)

/**
 * Per-app settings are kept by UID (the engine looks them up on every flow), but a UID isn't an app's for
 * good: installed again, it gets a new one, and after a reboot Android gives the old one to another app.
 * So this remembers which packages each setting was made for, and moves the setting along with them.
 * While its app isn't installed, a setting is parked under a made-up UID below -1 (-1 is "unknown owner"):
 * nobody inherits it, and it's back in force when the app is.
 */
object Owners {
    private val _changed = MutableSharedFlow<PackageChange>(extraBufferCapacity = 64)

    /** Apps installed, updated or removed while Warden runs; settings have already been moved. */
    val changed: SharedFlow<PackageChange> = _changed.asSharedFlow()

    @Volatile private var known: Map<Int, Set<String>> = emptyMap()
    private lateinit var prefs: SharedPreferences
    private lateinit var pm: PackageManager

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (!intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) { // an update keeps its UID
                relink()
                // Android turns skipped packages into UIDs when the tunnel is built: without a rebuild,
                // a skipped app that's back under a new UID would be filtered and logged like any other.
                val added = intent.action == Intent.ACTION_PACKAGE_ADDED
                if (added && intent.data?.schemeSpecificPart in AppRules.excluded.value) Rules.restart()
            }
            _changed.tryEmit(PackageChange(intent.getIntExtra(Intent.EXTRA_UID, UNKNOWN_UID)))
        }
    }

    /** Called once, by [Rules.init], after every setting has been read. */
    internal fun init(context: Context) {
        val app = context.applicationContext
        pm = app.packageManager
        prefs = app.getSharedPreferences("owners", Context.MODE_PRIVATE)
        known = prefs.all.mapNotNull { (key, value) ->
            val uid = key.toIntOrNull() ?: return@mapNotNull null
            uid to (value as? Set<*> ?: return@mapNotNull null).filterIsInstance<String>().toSet()
        }.toMap()
        // Only the system can send these, so they need no exported flag.
        app.registerReceiver(
            receiver,
            IntentFilter(Intent.ACTION_PACKAGE_ADDED).apply {
                addAction(Intent.ACTION_PACKAGE_REMOVED)
                addDataScheme("package")
            },
        )
        relink()
    }

    /** The package a parked setting waits for, or null if it was never known. */
    fun packageOf(uid: Int): String? = known[uid]?.firstOrNull()

    /** A setting is being made for [uid]: note whose it is while the app is still there to ask about. */
    @Synchronized internal fun remember(uid: Int) {
        if (uid < 0 || !canMove(uid) || uid in known) return
        val packages = packagesOf(uid).orEmpty()
        if (packages.isNotEmpty()) save(known + (uid to packages))
    }

    @Synchronized private fun relink() {
        // Settings from before owners were remembered belong to the app that's there now, or to nobody known.
        val used = (AppRules.uids() + Rules.uids() + Routing.routes.value.keys).filter(::canMove).mapNotNull { uid ->
            (known[uid] ?: if (uid < 0) emptySet() else packagesOf(uid))?.let { uid to it }
        }.toMap()
        val (next, moves) = relink(used, ::packagesOf, ::uidOf)
        if (moves.isNotEmpty()) {
            // Settings first: if Warden dies between the two writes, none is left where another app could inherit it.
            AppRules.move(moves)
            Rules.move(moves)
            Routing.move(moves)
        }
        save(next)
        val back = moves.values.filter { it >= 0 }
        if (back.isNotEmpty()) Rules.reset(back.joinToString(","))
    }

    private fun save(next: Map<Int, Set<String>>) {
        if (next == known) return
        known = next
        prefs.edit().clear().apply { next.forEach { (uid, packages) -> putStringSet(uid.toString(), packages) } }.apply()
    }

    /** Android's own UIDs never change hands, and other profiles' apps can't be asked about. */
    private fun canMove(uid: Int) = uid < UNKNOWN_UID ||
        (!AppRules.isCore(uid) && uid / AppRules.PER_USER_RANGE == Process.myUid() / AppRules.PER_USER_RANGE)

    /** Null if Android won't say, which must not read as "removed". */
    private fun packagesOf(uid: Int): Set<String>? = runCatching { pm.getPackagesForUid(uid).orEmpty().toSet() }.getOrNull()

    private fun uidOf(pkg: String): Int? = runCatching { pm.getPackageUid(pkg, 0) }.getOrNull()
}

/**
 * Where each setting belongs now: the new owners, and the UIDs that changed (old to new). A UID still holding
 * any of its remembered packages keeps its settings; otherwise they follow a package that's installed
 * elsewhere, or get parked. [packagesOf] returns null when it can't tell, which leaves that UID alone.
 */
internal fun relink(
    owners: Map<Int, Set<String>>,
    packagesOf: (Int) -> Set<String>?,
    uidOf: (String) -> Int?,
): Pair<Map<Int, Set<String>>, Map<Int, Int>> {
    val next = mutableMapOf<Int, Set<String>>()
    val moves = mutableMapOf<Int, Int>()
    var parked = minOf(UNKNOWN_UID, owners.keys.minOrNull() ?: 0)
    owners.forEach { (uid, packages) ->
        val now = if (uid < 0) emptySet() else packagesOf(uid)
        val stays = now == null || now.any { it in packages }
        val to = if (stays) uid else packages.firstNotNullOfOrNull(uidOf) ?: if (uid < 0) uid else --parked
        if (to != uid) moves[uid] = to
        // Apps that joined a shared UID later are covered by its settings too, so they count as owners.
        next[to] = next[to].orEmpty() + packages + (if (stays) now.orEmpty() else emptySet())
    }
    return next to moves
}

/** These settings under their new keys, all at once (two apps can swap). One already made under the new key wins. */
internal fun <K, V> Map<K, V>.rekeyed(newKey: (K) -> K): Map<K, V> {
    val (stay, go) = entries.partition { newKey(it.key) == it.key }
    return go.associate { newKey(it.key) to it.value } + stay.associate { it.key to it.value }
}

internal const val UNKNOWN_UID = -1

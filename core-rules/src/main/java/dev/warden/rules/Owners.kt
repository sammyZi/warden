package dev.warden.rules

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Process
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/** The app under [uid] was installed, updated or removed. */
class PackageChange(val uid: Int)

/**
 * Settings, history and data usage are kept by UID (the engine looks rules up on every flow), but a UID isn't
 * an app's for good: installed again, it gets a new one, and after a reboot Android gives the old one to
 * another app. So this remembers which app each UID belongs to, and its name, also after it's removed:
 * - A removed app keeps its UID here, so what it did and its rules still show under its name.
 * - Installed again, everything moves to its new UID.
 * - If another app gets its UID first, everything is parked under a made-up one below -1 (-1 is "unknown").
 */
object Owners {
    private val _changed = MutableSharedFlow<PackageChange>(extraBufferCapacity = 64)

    /** Apps installed, updated or removed while Warden runs; settings have already been moved. */
    val changed: SharedFlow<PackageChange> = _changed.asSharedFlow()

    private val _installed = MutableStateFlow<Set<Int>?>(null)

    /** UIDs of the apps on the phone now; null until known. */
    val installed: StateFlow<Set<Int>?> = _installed.asStateFlow()

    private val moves = Channel<Map<Int, Int>>(Channel.UNLIMITED)
    private val pendingMoves = AtomicInteger()

    @Volatile private var known: Map<Int, Set<String>> = emptyMap()

    /** Old UID to new, for whoever still holds an old one (an open page, the live log). */
    @Volatile private var former: Map<Int, Int> = emptyMap()
    private lateinit var prefs: SharedPreferences
    private lateinit var names: SharedPreferences
    private lateinit var pm: PackageManager
    private val scope = CoroutineScope(Dispatchers.IO)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val pkg = intent.data?.schemeSpecificPart
            val added = intent.action == Intent.ACTION_PACKAGE_ADDED
            if (added && pkg != null) scope.launch { noteNames(listOf(pkg)) }
            if (!intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) { // an update keeps its UID
                relink()
                // Android turns skipped packages into UIDs when the tunnel is built: without a rebuild,
                // a skipped app that's back under a new UID would be filtered and logged like any other.
                if (added && pkg in AppRules.excluded.value) Rules.restart()
            }
            _changed.tryEmit(PackageChange(intent.getIntExtra(Intent.EXTRA_UID, UNKNOWN_UID)))
        }
    }

    /** Called once, by [Rules.init], after every setting has been read. */
    internal fun init(context: Context) {
        val app = context.applicationContext
        pm = app.packageManager
        prefs = app.getSharedPreferences("owners", Context.MODE_PRIVATE)
        names = app.getSharedPreferences("app_names", Context.MODE_PRIVATE)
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
        // Off the main thread: a name is a slow lookup. They must be noted while the app is still there to ask.
        scope.launch { noteNames(known.filterKeys { !gone(it) }.values.flatten().filter { it !in names }) }
    }

    /** Is the app under [uid] known not to be on the phone? Pass a collected [installed] to follow changes. */
    fun gone(uid: Int, installed: Set<Int>? = _installed.value): Boolean =
        uid < UNKNOWN_UID || (installed != null && uid in known && uid !in installed)

    /** The name of an app that's no longer under [uid], or null if it was never known. */
    fun nameOf(uid: Int): String? {
        val packages = known[current(uid)] ?: return null
        return packages.firstNotNullOfOrNull(::nameOf) ?: packages.firstOrNull()
    }

    /** The last name [pkg] had, installed or not. */
    fun nameOf(pkg: String): String? = names.getString(pkg, null)

    /** Where the app that had [uid] is now. */
    fun current(uid: Int): Int = if (uid in known) uid else former[uid] ?: uid

    /** Calls [apply] for every change of UIDs (old to new), so stored data can follow. For one collector. */
    suspend fun onMoves(apply: suspend (Map<Int, Int>) -> Unit) {
        for (m in moves) {
            apply(m)
            pendingMoves.decrementAndGet()
        }
    }

    /** Forgets removed apps with no setting left and no data under any of [used]. */
    @Synchronized fun prune(used: Set<Int>) {
        if (_installed.value == null || pendingMoves.get() > 0) return
        val keep = used + settings()
        save(known.filterKeys { !gone(it) || it in keep })
        val packages = known.values.flatten().toSet() + AppRules.excluded.value
        val stale = names.all.keys - packages
        if (stale.isNotEmpty()) names.edit().apply { stale.forEach(::remove) }.apply()
    }

    @Synchronized private fun relink() {
        val apps = installedApps() ?: return // Android won't say, which must not read as "all removed"
        val settings = settings()
        // Settings from before owners were remembered: with no app there, they belong to nobody known.
        val orphans = settings.filter { it !in known && it !in apps }.associateWith { emptySet<String>() }
        val (next, moved) = relink(orphans + known, apps)
        if (moved.isNotEmpty()) {
            // Settings first: if Warden dies between the two writes, none is left where another app could inherit it.
            AppRules.move(moved)
            Rules.move(moved)
            Routing.move(moved)
            former = former.mapValues { moved[it.value] ?: it.value } + moved
        }
        save(next)
        _installed.value = apps.keys
        if (moved.isEmpty()) return
        // ponytail: queued in memory; if Warden dies right here, old history stays under the old UID.
        pendingMoves.incrementAndGet()
        moves.trySend(moved)
        val back = moved.filter { (from, to) -> from in settings && to >= 0 }.values
        if (back.isNotEmpty()) Rules.reset(back.joinToString(","))
    }

    private fun settings(): Set<Int> = (AppRules.uids() + Rules.uids() + Routing.routes.value.keys).filter(::canMove).toSet()

    private fun save(next: Map<Int, Set<String>>) {
        if (next == known) return
        known = next
        prefs.edit().clear().apply { next.forEach { (uid, packages) -> putStringSet(uid.toString(), packages) } }.apply()
    }

    private fun noteNames(packages: List<String>) {
        val found = packages.mapNotNull { pkg ->
            runCatching { pkg to pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrNull()
        }
        if (found.isNotEmpty()) names.edit().apply { found.forEach { (pkg, name) -> putString(pkg, name) } }.apply()
    }

    /** Android's own UIDs never change hands, and other profiles' apps can't be asked about. */
    private fun canMove(uid: Int) = uid < UNKNOWN_UID ||
        (!AppRules.isCore(uid) && uid / AppRules.PER_USER_RANGE == Process.myUid() / AppRules.PER_USER_RANGE)

    private fun installedApps(): Map<Int, Set<String>>? = runCatching {
        pm.getInstalledApplications(0).filter { canMove(it.uid) }.groupBy({ it.uid }, { it.packageName }).mapValues { it.value.toSet() }
    }.getOrNull()?.ifEmpty { null } // Warden itself is always there
}

/**
 * Who each UID belongs to now that exactly [installed] is on the phone, and the UIDs that changed (old to new).
 * An app keeps its UID, also when it's removed, until it turns up under another one or another app has it.
 */
internal fun relink(owners: Map<Int, Set<String>>, installed: Map<Int, Set<String>>): Pair<Map<Int, Set<String>>, Map<Int, Int>> {
    val uidOf = installed.flatMap { (uid, packages) -> packages.map { it to uid } }.toMap()
    val next = mutableMapOf<Int, Set<String>>()
    val moves = mutableMapOf<Int, Int>()
    var parked = minOf(UNKNOWN_UID, owners.keys.minOrNull() ?: 0)
    owners.forEach { (uid, packages) ->
        val here = installed[uid].orEmpty()
        val to = if (here.any { it in packages }) {
            uid
        } else {
            packages.firstNotNullOfOrNull(uidOf::get) ?: if (here.isEmpty()) uid else --parked
        }
        if (to != uid) moves[uid] = to
        next[to] = next[to].orEmpty() + packages
    }
    // New apps, and ones that joined a shared UID: its settings cover them too.
    installed.forEach { (uid, packages) -> next[uid] = next[uid].orEmpty() + packages }
    return next to moves
}

/** These settings under their new keys, all at once (two apps can swap). One already made under the new key wins. */
internal fun <K, V> Map<K, V>.rekeyed(newKey: (K) -> K): Map<K, V> {
    val (stay, go) = entries.partition { newKey(it.key) == it.key }
    return go.associate { newKey(it.key) to it.value } + stay.associate { it.key to it.value }
}

internal const val UNKNOWN_UID = -1

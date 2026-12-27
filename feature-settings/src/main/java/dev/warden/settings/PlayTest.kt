package dev.warden.settings

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import dev.warden.design.ButtonKind
import dev.warden.design.Spacing
import dev.warden.design.Warden
import dev.warden.design.WardenButton
import dev.warden.rules.PLAY_BUILD
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import dev.warden.design.R as DesignR

/**
 * GitHub version only: asks people to join the closed test on Google Play, which needs 12 testers for 14 days.
 * The owner switches it from GitHub: it shows while the latest release's notes contain [MARKER], which
 * [UpdateCheck] reads. Off until then, and for anyone who turned update alerts off.
 */
internal object PlayTest {
    fun isOpen(releaseNotes: String) = MARKER in releaseNotes

    private val _open = MutableStateFlow(false)

    /** The owner's switch: whether Settings offers the test. */
    val open: StateFlow<Boolean> = _open.asStateFlow()

    private val _due = MutableStateFlow(false)

    /** Whether the message is on screen: asked for in Settings, or its time to ask has come. */
    val due: StateFlow<Boolean> = _due.asStateFlow()

    @Volatile private var wanted = false

    fun show(context: Context) {
        wanted = true
        refresh(context)
    }

    fun save(context: Context, open: Boolean) {
        prefs(context).edit().putBoolean(OPEN, open).apply()
        refresh(context)
    }

    fun refresh(context: Context) {
        val p = prefs(context)
        _open.value = p.getBoolean(OPEN, false)
        _due.value = _open.value && (wanted || isDue(p.getLong(ASKED, 0), System.currentTimeMillis()))
    }

    /** Once a day at most. A time in the future means the clock was set back, so ask. */
    internal fun isDue(askedAt: Long, now: Long) = askedAt != NEVER && now - askedAt !in 0 until DAY_MS

    fun answered(context: Context, never: Boolean) {
        wanted = false
        val p = prefs(context)
        p.edit().putLong(ASKED, nextAsked(p.getLong(ASKED, 0), never, System.currentTimeMillis())).apply()
        refresh(context)
    }

    /** "Not now" on a message opened from Settings doesn't undo an earlier "Don't ask again". */
    internal fun nextAsked(askedAt: Long, never: Boolean, now: Long) = if (never || askedAt == NEVER) NEVER else now

    private fun prefs(context: Context) = context.getSharedPreferences("play_test", Context.MODE_PRIVATE)

    private const val MARKER = "<!-- play-test: on -->"
    private const val OPEN = "open"
    private const val ASKED = "asked_at"
    private const val NEVER = -1L
    private const val DAY_MS = 24 * 60 * 60 * 1000L
}

private enum class Step(@StringRes val label: Int, val url: String) {
    Group(R.string.play_test_group, "https://groups.google.com/g/app-testing57"),
    Join(R.string.play_test_join, "https://play.google.com/apps/testing/dev.warden"),
    Install(R.string.play_test_install, "https://play.google.com/store/apps/details?id=dev.warden"),
}

/** Google Play's own icon, from the phone's Play Store app, so none is bundled. Null on a phone without it. */
@Composable
private fun playStoreIcon(): ImageBitmap? {
    val context = LocalContext.current
    val px = with(LocalDensity.current) { 40.dp.roundToPx() }
    return remember(px) {
        runCatching {
            val icon = context.packageManager.getApplicationIcon("com.android.vending")
            Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888).also {
                icon.setBounds(0, 0, px, px)
                icon.draw(Canvas(it))
            }.asImageBitmap()
        }.getOrNull()
    }
}

/** Opens the message at any time, also after "Don't ask again". There only while the test is open. */
@Composable
internal fun PlayTestRow() {
    val open by PlayTest.open.collectAsState()
    if (PLAY_BUILD || !open) return
    val context = LocalContext.current
    val c = Warden.colors
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).clickable(role = Role.Button) { PlayTest.show(context) },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.m),
    ) {
        playStoreIcon()?.let { Image(it, null, Modifier.size(36.dp)) }
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.play_test_row), style = Warden.type.body)
            Text(stringResource(R.string.play_test_row_note), style = Warden.type.label, color = c.muted)
        }
        Icon(painterResource(DesignR.drawable.ph_caret_right), null, Modifier.size(18.dp), tint = c.muted)
    }
    HorizontalDivider(color = c.outline)
}

/** Stays open while the links are followed, so all three steps can be done in order. */
@Composable
fun PlayTestPrompt() {
    if (PLAY_BUILD) return
    val context = LocalContext.current
    val due by PlayTest.due.collectAsState()
    if (!due) return
    val links = LocalUriHandler.current
    val answer = { never: Boolean -> PlayTest.answered(context, never) }
    AlertDialog(
        onDismissRequest = { answer(false) },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.m)) {
                playStoreIcon()?.let { Image(it, null, Modifier.size(40.dp)) }
                Text(stringResource(R.string.play_test_title), style = Warden.type.title)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
                Text(stringResource(R.string.play_test_body), style = Warden.type.body)
                Step.entries.forEach { step ->
                    WardenButton(
                        stringResource(step.label),
                        { runCatching { links.openUri(step.url) } }, // throws on a phone without a browser
                        Modifier.fillMaxWidth(),
                        ButtonKind.Tonal,
                    )
                }
                Text(stringResource(R.string.play_test_note), style = Warden.type.label, color = Warden.colors.muted)
            }
        },
        confirmButton = { WardenButton(stringResource(R.string.play_test_later), { answer(false) }, kind = ButtonKind.Text) },
        dismissButton = { WardenButton(stringResource(R.string.play_test_never), { answer(true) }, kind = ButtonKind.Text) },
        containerColor = Warden.colors.surface,
    )
}

package dev.warden.settings

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import dev.warden.design.ButtonKind
import dev.warden.design.Spacing
import dev.warden.design.Warden
import dev.warden.design.WardenButton
import dev.warden.design.highlighted
import dev.warden.rules.PLAY_BUILD

/**
 * GitHub version only: asks people to join the closed test on Google Play, which needs 12 testers for 14 days.
 * The owner switches it from GitHub: it shows while the latest release's notes contain [MARKER], which the daily
 * [UpdateCheck] reads. Off until then, and for anyone who turned update alerts off.
 */
internal object PlayTest {
    fun isOpen(releaseNotes: String) = MARKER in releaseNotes

    fun save(context: Context, open: Boolean) = prefs(context).edit().putBoolean(OPEN, open).apply()

    fun isDue(context: Context): Boolean {
        if (PLAY_BUILD || !UpdateCheck.enabled(context)) return false
        val p = prefs(context)
        return p.getBoolean(OPEN, false) && isDue(p.getLong(ASKED, 0), System.currentTimeMillis())
    }

    /** Once a day at most. A time in the future means the clock was set back, so ask. */
    internal fun isDue(askedAt: Long, now: Long) = askedAt != NEVER && now - askedAt !in 0 until DAY_MS

    fun answered(context: Context, never: Boolean) =
        prefs(context).edit().putLong(ASKED, if (never) NEVER else System.currentTimeMillis()).apply()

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

/** Stays open while the links are followed, so all three steps can be done in order. */
@Composable
fun PlayTestPrompt() {
    if (PLAY_BUILD) return
    val context = LocalContext.current
    var show by rememberSaveable { mutableStateOf(PlayTest.isDue(context)) }
    if (!show) return
    val links = LocalUriHandler.current
    val answer = { never: Boolean ->
        PlayTest.answered(context, never)
        show = false
    }
    AlertDialog(
        onDismissRequest = { answer(false) },
        title = { Text(highlighted(stringResource(R.string.play_test_title)), style = Warden.type.title) },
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

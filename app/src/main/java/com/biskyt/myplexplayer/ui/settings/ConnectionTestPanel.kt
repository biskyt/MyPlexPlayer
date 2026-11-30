package com.biskyt.myplexplayer.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.tv.material3.Text
import com.biskyt.myplexplayer.R
import com.biskyt.myplexplayer.core.plex.PlexAddressKind
import com.biskyt.myplexplayer.core.plex.PlexException
import com.biskyt.myplexplayer.core.plex.PlexProbe
import com.biskyt.myplexplayer.data.ConnectionTest
import com.biskyt.myplexplayer.data.db.PlaylistEntity
import com.biskyt.myplexplayer.data.userMessage
import com.biskyt.myplexplayer.ui.common.BoardHelpText
import com.biskyt.myplexplayer.ui.common.BoardOption
import com.biskyt.myplexplayer.ui.common.BoardOptionText
import com.biskyt.myplexplayer.ui.common.BoardPanel
import com.biskyt.myplexplayer.ui.common.BoardPanelText
import com.biskyt.myplexplayer.ui.common.BoardPanelTitle
import com.biskyt.myplexplayer.ui.common.quietFocus
import com.biskyt.myplexplayer.ui.common.rememberFirstFocus
import com.biskyt.myplexplayer.ui.theme.Palette
import com.biskyt.myplexplayer.ui.theme.bd

/**
 * Settings › Servers' Test connection for server [name]: each address plex.tv gives for it, with its kind (local,
 * remote, or a relay, never used) and what happened there ([test]; null while it runs). "Test again" ([onAgain]) runs it
 * again. With no sign-in, "Sign in to Plex" ([onSignIn]) takes its place. On a phone, the panel is a sheet (see SidePanel).
 */
@Composable
internal fun ConnectionTestPanel(name: String, test: ConnectionTest?, onAgain: () -> Unit, onSignIn: () -> Unit, onDismiss: () -> Unit) =
    BoardPanel(onDismiss) {
        BoardPanelTitle(stringResource(R.string.settings_server_test_title, name), Modifier.padding(bottom = 6.bd))
        // First, so that the remote is on it while the test runs, and the list scrolls under it.
        val signIn = test == ConnectionTest.NoSignIn
        BoardOption(
            stringResource(if (signIn) R.string.settings_plex_sign_in else R.string.settings_server_test_again),
            modifier = rememberFirstFocus(),
            onClick = if (signIn) onSignIn else onAgain
        )
        val note = when (test) {
            null -> stringResource(R.string.settings_server_testing)
            is ConnectionTest.Tried ->
                stringResource(if (test.probes.isEmpty()) R.string.settings_server_test_none else R.string.settings_server_test_help)
            ConnectionTest.NoSignIn -> stringResource(R.string.settings_server_test_no_sign_in)
            ConnectionTest.NotListed -> stringResource(R.string.settings_server_test_not_listed)
            is ConnectionTest.PlexTvFailed -> stringResource(R.string.settings_server_test_plex_tv, plexTvFailure(test.error))
        }
        BoardPanelText(note, Modifier.padding(vertical = 8.bd))
        (test as? ConnectionTest.Tried)?.probes?.forEach { ProbeRow(it) }
    }

/** Why plex.tv failed: the app's own text for a PlexException (no address or token), else only the failure's name. */
private fun plexTvFailure(e: Throwable): String = (e as? PlexException)?.userMessage() ?: e.javaClass.simpleName

/**
 * One address and what happened there. It is information, not a button: it takes the remote only so that Up and Down
 * scroll the list, and shows it quietly (see quietFocus).
 */
@Composable
private fun ProbeRow(probe: PlexProbe) = Column(
    Modifier.fillMaxWidth().quietFocus(ProbeShape).padding(horizontal = 14.bd, vertical = 6.bd),
    verticalArrangement = Arrangement.spacedBy(1.bd)
) {
    Text(probeLine(probe), style = BoardOptionText.current)
    Text(probe.address, style = BoardHelpText.current, color = Palette.textDim)
}

private val ProbeShape = RoundedCornerShape(10.bd)

/** The kind of address, as the server's row and Test connection name it; null (not checked yet) too. */
@Composable
internal fun addressKindLabel(kind: PlexAddressKind?): String = stringResource(
    when (kind) {
        PlexAddressKind.LOCAL -> R.string.settings_server_local
        PlexAddressKind.REMOTE -> R.string.settings_server_remote
        PlexAddressKind.RELAY -> R.string.settings_server_relay
        null -> R.string.settings_server_not_checked
    }
)

/** The kind of address saved with [p] (see PlaylistEntity.addressKind); null if not checked yet. */
internal fun addressKindOf(p: PlaylistEntity): PlexAddressKind? = PlexAddressKind.entries.firstOrNull { it.name == p.addressKind }

/** [probe]'s line: its kind, then what happened ("Local · Answered in 12 ms"). A relay is never tried. */
@Composable
private fun probeLine(probe: PlexProbe): String {
    val kind = addressKindLabel(probe.kind)
    val error = probe.error.orEmpty()
    val outcome = when (probe.outcome) {
        PlexProbe.Outcome.ANSWERED -> stringResource(R.string.settings_server_test_answered, probe.ms)
        PlexProbe.Outcome.OTHER_SERVER -> stringResource(R.string.settings_server_test_other_server)
        PlexProbe.Outcome.NO_ANSWER -> stringResource(R.string.settings_server_test_no_answer)
        PlexProbe.Outcome.REFUSED -> stringResource(R.string.settings_server_test_refused)
        PlexProbe.Outcome.NO_DNS -> stringResource(R.string.settings_server_test_no_dns)
        PlexProbe.Outcome.TLS_FAILED -> stringResource(R.string.settings_server_test_tls, error)
        PlexProbe.Outcome.FAILED -> stringResource(R.string.settings_server_test_failed, error)
        PlexProbe.Outcome.NOT_USED -> return kind
    }
    return "$kind · $outcome"
}

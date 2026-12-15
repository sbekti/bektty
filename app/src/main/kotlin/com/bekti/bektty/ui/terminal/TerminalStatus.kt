package com.bekti.bektty.ui.terminal

import android.content.res.Resources
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.bekti.bektty.R
import com.bekti.bektty.data.Host
import com.bekti.bektty.session.ConnectFailure
import com.bekti.bektty.session.ConnectFailure.Reason
import com.bekti.bektty.session.Status
import com.bekti.bektty.session.Workspace

/** Progress or a failure, centered, until the first terminal opens. */
@Composable
internal fun StartingUp(workspace: Workspace, status: Status) {
    Column(
        Modifier.fillMaxSize().padding(32.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        if (status is Status.Failed) {
            FailureText(status.failure, workspace.host.displayName, TextAlign.Center)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = workspace::disconnect) { Text(stringResource(R.string.close)) }
                TextButton(onClick = workspace::retry) { Text(stringResource(R.string.try_again)) }
            }
        } else {
            CircularProgressIndicator(color = TerminalForeground)
            Text(
                stringResource(R.string.connecting_to, workspace.host.displayName),
                color = TerminalForeground,
                style = MaterialTheme.typography.bodyLarge
            )
        }
    }
}

/**
 * A slim line under the top bar while reconnecting, after reconnecting failed, or while another
 * tmux client holds the window smaller than this screen.
 */
@Composable
internal fun StatusBanner(workspace: Workspace, status: Status) {
    when (status) {
        Status.Reconnecting -> Column(Modifier.fillMaxWidth()) {
            Text(
                stringResource(R.string.reconnecting),
                color = TerminalForeground,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
            )
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = TerminalForeground)
        }

        Status.Asleep -> Text(
            stringResource(R.string.asleep),
            color = TerminalForeground,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
        )

        is Status.Failed -> Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.weight(1f)) { FailureText(status.failure, workspace.host.displayName, TextAlign.Start) }
            TextButton(onClick = workspace::disconnect) { Text(stringResource(R.string.close)) }
            TextButton(onClick = workspace::retry) { Text(stringResource(R.string.try_again)) }
        }

        Status.Connected -> workspace.limitedTo?.let { (columns, rows) ->
            val rex = workspace.host.multiplexer == Host.Multiplexer.Rex
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    stringResource(if (rex) R.string.rex_size_limited else R.string.size_limited, columns, rows),
                    color = TerminalForeground,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = workspace::takeOver) {
                    Text(stringResource(if (rex) R.string.take_over else R.string.detach_others_short))
                }
            }
        }

        else -> Unit
    }
}

@Composable
private fun FailureText(failure: ConnectFailure, host: String, align: TextAlign) {
    Column(Modifier.widthIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(LocalResources.current.failureMessage(failure, host), color = TerminalForeground, textAlign = align)
        // What the server or library said, for the cases where it helps.
        failure.detail?.takeIf { failure.reason !in MESSAGE_HAS_DETAIL }?.let {
            Text(
                it,
                color = TerminalForeground.copy(alpha = 0.7f),
                style = MaterialTheme.typography.bodySmall,
                textAlign = align
            )
        }
    }
}

/** Says in plain words why connecting to [host] failed. */
internal fun Resources.failureMessage(failure: ConnectFailure, host: String): String = when (failure.reason) {
    Reason.HostNotFound -> getString(R.string.failure_host_not_found, host)
    Reason.Refused -> getString(R.string.failure_refused, host)
    Reason.Unreachable -> getString(R.string.failure_unreachable, host)
    Reason.HostKeyChanged -> getString(R.string.failure_host_key_changed, host)
    Reason.KeyMissing -> getString(R.string.failure_key_missing)
    Reason.SignInRejected -> getString(R.string.failure_sign_in, host)
    Reason.Canceled -> getString(R.string.failure_canceled)
    Reason.EternalTerminal -> getString(R.string.failure_eternal_terminal, host)
    Reason.Tmux -> getString(R.string.failure_tmux, host)
    Reason.TmuxTooOld -> getString(R.string.failure_tmux_too_old, host, failure.detail)
    Reason.Rex -> getString(R.string.failure_rex, host)
    Reason.Lost -> getString(R.string.failure_lost, host)
    Reason.JumpHostMissing -> getString(R.string.failure_jump_host_missing)
    Reason.JumpHostLoop -> getString(R.string.failure_jump_host_loop)
    Reason.TailscaleSignIn -> getString(R.string.failure_tailscale_sign_in, host)
    Reason.Other -> getString(R.string.failure_other, host)
}

// Failures whose message already says what the detail would.
private val MESSAGE_HAS_DETAIL = setOf(Reason.HostKeyChanged, Reason.TmuxTooOld)

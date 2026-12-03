package com.bekti.bektty.ui.terminal

import android.app.Activity
import android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
import android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.bekti.bektty.R
import com.bekti.bektty.session.ConnectFailure
import com.bekti.bektty.session.ConnectFailure.Reason
import com.bekti.bektty.session.Status
import com.bekti.bektty.session.Tab
import com.bekti.bektty.session.Workspace
import com.bekti.bektty.terminal.TerminalTheme
import com.bekti.bektty.terminal.TerminalView
import com.bekti.bektty.ui.components.ConfirmDialog

/** Terminal colors as Compose colors, for the chrome around the terminal. */
internal val TerminalBackground = Color(TerminalTheme.BACKGROUND)
internal val TerminalForeground = Color(TerminalTheme.FOREGROUND)

/** A confirmation for an action that stops programs. */
private sealed interface Confirm {
    data class CloseTab(val tab: Tab) : Confirm

    data object ClosePane : Confirm

    data object Disconnect : Confirm
}

/**
 * A host's terminals. Back leaves them running. Disconnect, or Detach with tmux, ends the workspace,
 * after which the screen closes.
 */
@Composable
fun TerminalScreen(workspace: Workspace, onBack: () -> Unit) {
    var confirm by remember { mutableStateOf<Confirm?>(null) }
    DarkSystemBars()

    Column(Modifier.fillMaxSize().background(TerminalBackground)) {
        TerminalTopBar(
            workspace = workspace,
            onBack = onBack,
            onCloseTab = { confirm = Confirm.CloseTab(it) },
            onClosePane = { confirm = Confirm.ClosePane },
            onDisconnect = { if (workspace.keepsRunning) workspace.disconnect() else confirm = Confirm.Disconnect }
        )
        val status = workspace.status
        if (workspace.started) StatusBanner(workspace, status)
        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
                )
        ) {
            TerminalArea(workspace)
            if (!workspace.started) StartingUp(workspace, status)
        }
    }

    workspace.prompt?.let { PromptDialog(it, workspace.host.displayName) }

    when (val pending = confirm) {
        null -> Unit

        is Confirm.CloseTab -> ConfirmDialog(
            title = stringResource(R.string.close_tab_title, pending.tab.title ?: stringResource(R.string.shell)),
            text = stringResource(R.string.programs_stop),
            confirmLabel = stringResource(R.string.close),
            onConfirm = { workspace.closeTab(pending.tab) },
            onDismiss = { confirm = null }
        )

        Confirm.ClosePane -> ConfirmDialog(
            title = stringResource(R.string.close_pane_title),
            text = stringResource(R.string.programs_stop),
            confirmLabel = stringResource(R.string.close),
            onConfirm = workspace::closePane,
            onDismiss = { confirm = null }
        )

        Confirm.Disconnect -> ConfirmDialog(
            title = stringResource(R.string.disconnect_title, workspace.host.displayName),
            text = stringResource(R.string.disconnect_body),
            confirmLabel = stringResource(R.string.disconnect),
            onConfirm = workspace::disconnect,
            onDismiss = { confirm = null }
        )
    }
}

/** The selected tab's panes. Shown before the first tab too, so the shell starts at the right size. */
@Composable
private fun TerminalArea(workspace: Workspace) {
    val tab = workspace.selected
    AndroidView(
        factory = { context ->
            TerminalView(context).apply {
                onGrid = workspace::resize
                post { requestFocus() }
            }
        },
        update = { view ->
            if (tab == null) return@AndroidView
            view.onFocusPane = { workspace.focus(tab, it) }
            view.show(tab.tree, tab.panes, tab.focusedId)
        },
        modifier = Modifier.fillMaxSize()
    )
}

/** Progress or a failure, centered, until the first terminal opens. */
@Composable
private fun StartingUp(workspace: Workspace, status: Status) {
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

/** A slim line under the top bar while reconnecting, or after reconnecting failed. */
@Composable
private fun StatusBanner(workspace: Workspace, status: Status) {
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

        is Status.Failed -> Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 4.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.weight(1f)) { FailureText(status.failure, workspace.host.displayName, TextAlign.Start) }
            TextButton(onClick = workspace::disconnect) { Text(stringResource(R.string.close)) }
            TextButton(onClick = workspace::retry) { Text(stringResource(R.string.try_again)) }
        }

        else -> Unit
    }
}

@Composable
private fun FailureText(failure: ConnectFailure, host: String, align: TextAlign) {
    Column(Modifier.widthIn(max = 560.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(failureMessage(failure, host), color = TerminalForeground, textAlign = align)
        // What the server or library said, for the cases where it helps.
        failure.detail?.takeIf { failure.reason != Reason.HostKeyChanged }?.let {
            Text(
                it,
                color = TerminalForeground.copy(alpha = 0.7f),
                style = MaterialTheme.typography.bodySmall,
                textAlign = align
            )
        }
    }
}

@Composable
private fun failureMessage(failure: ConnectFailure, host: String): String = when (failure.reason) {
    Reason.HostNotFound -> stringResource(R.string.failure_host_not_found, host)
    Reason.Refused -> stringResource(R.string.failure_refused, host)
    Reason.Unreachable -> stringResource(R.string.failure_unreachable, host)
    Reason.HostKeyChanged -> stringResource(R.string.failure_host_key_changed, host)
    Reason.KeyMissing -> stringResource(R.string.failure_key_missing)
    Reason.SignInRejected -> stringResource(R.string.failure_sign_in, host)
    Reason.Canceled -> stringResource(R.string.failure_canceled)
    Reason.EternalTerminal -> stringResource(R.string.failure_eternal_terminal, host)
    Reason.Tmux -> stringResource(R.string.failure_tmux, host)
    Reason.Lost -> stringResource(R.string.failure_lost, host)
    Reason.Other -> stringResource(R.string.failure_other, host)
}

/** Light status and navigation bar icons over the dark terminal, restored on leaving. */
@Composable
private fun DarkSystemBars() {
    val view = LocalView.current
    DisposableEffect(view) {
        val controller = (view.context as? Activity)?.window?.insetsController
        val light = APPEARANCE_LIGHT_STATUS_BARS or APPEARANCE_LIGHT_NAVIGATION_BARS
        val previous = controller?.systemBarsAppearance ?: 0
        controller?.setSystemBarsAppearance(0, light)
        onDispose { controller?.setSystemBarsAppearance(previous and light, light) }
    }
}

package com.bekti.bektty.session

import android.app.AlarmManager
import android.app.ForegroundServiceStartNotAllowedException
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.bekti.bektty.data.Host
import com.bekti.bektty.data.SavedWorkspace
import com.bekti.bektty.data.Settings
import com.bekti.bektty.data.Vault
import com.bekti.bektty.diag.Logger
import com.bekti.bektty.terminal.Alert
import kotlin.coroutines.resume
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/** The open workspaces, one per host. They run while [SessionService] keeps the app alive. */
class Sessions(private val context: Context, private val vault: Vault) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val open = MutableStateFlow<List<Workspace>>(emptyList())
    val workspaces: StateFlow<List<Workspace>> = open.asStateFlow()

    // The device's default network, or null while it has none. Reconnecting waits for one, and
    // doesn't wait out its backoff when the device joins one.
    private val network = MutableStateFlow<Network?>(null)

    private val alerts = AlertNotifier(context)
    private val log = Logger("network")
    private val powerLog = Logger("power")
    private val settingsState = vault.settings.stateIn(scope, SharingStarted.Eagerly, Settings())
    private val settings get() = settingsState.value

    // True while the screen is off or the device is locked.
    private val locked = MutableStateFlow(false)

    // True once the device has been locked for as long as the user chose before disconnecting.
    private var disconnectDue = false
    private val savedWorkspaces = vault.data.map { it.savedWorkspaces }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    // The workspace whose terminal is on screen, if any.
    private var showing: Workspace? = null

    // BekTTY's version, which Rex shows for each client.
    private val version = context.packageManager.getPackageInfo(context.packageName, 0).versionName.orEmpty()

    init {
        scope.launch { reopen() }
        watchScreen()
        context.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    log.info("network available")
                    this@Sessions.network.value = network
                    // Connections made over the previous network may be dead without knowing it yet.
                    scope.launch { open.value.forEach { it.checkConnection() } }
                }

                override fun onLost(network: Network) {
                    // Another network may have become the default first.
                    if (this@Sessions.network.compareAndSet(network, null)) log.info("network lost")
                }
            }
        )
    }

    fun workspace(hostId: String): Workspace? = open.value.firstOrNull { it.host.id == hostId }

    /**
     * While the screen is off or the device locked, as after the power button or closing a cover, holds
     * back output and disconnects after the time the user chose. Unlocking takes output and reconnects.
     */
    private fun watchScreen() {
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        fun update() {
            locked.value = !power.isInteractive || keyguard.isKeyguardLocked
        }
        update()
        val screen = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = update()
        }
        // Exported, because SystemUI, not the system, sends USER_PRESENT, and a receiver that isn't exported
        // never gets it. Only the system and SystemUI may send these protected broadcasts.
        ContextCompat.registerReceiver(context, receiver, screen, ContextCompat.RECEIVER_EXPORTED)
        scope.launch {
            locked.collectLatest { locked ->
                Tailnet.setLocked(locked)
                disconnectDue = false
                open.value.forEach { it.quiet = quiet() }
                if (!locked) {
                    open.value.forEach(Workspace::wake)
                    return@collectLatest
                }
                val minutes = settings.disconnectAfter.minutes ?: return@collectLatest
                if (minutes > 0) awaitElapsed(minutes.minutes)
                powerLog.info("disconnecting after $minutes minutes locked")
                disconnectDue = true
                open.value.forEach(Workspace::sleep)
            }
        }
    }

    /** Whether to hold back output now: while locked, if the user chose to. */
    private fun quiet() = locked.value && settings.pauseOutputWhileLocked

    /**
     * Waits [duration] on the clock that counts deep sleep too, unlike delay(). The alarm doesn't wake the
     * device: it goes off the next time the device wakes after the time has passed.
     */
    private suspend fun awaitElapsed(duration: Duration) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        suspendCancellableCoroutine { done ->
            val alarm = AlarmManager.OnAlarmListener { done.resume(Unit) }
            val at = SystemClock.elapsedRealtime() + duration.inWholeMilliseconds
            alarms.set(AlarmManager.ELAPSED_REALTIME, at, SCREEN_OFF_ALARM, alarm, null)
            done.invokeOnCancellation { alarms.cancel(alarm) }
        }
    }

    /** Reopens the workspaces saved when the app last stopped, if the user wants that. */
    private suspend fun reopen() {
        val data = vault.data.first()
        if (!data.settings.reconnectOnLaunch) return
        for (saved in data.savedWorkspaces) {
            val host = data.hosts.firstOrNull { it.id == saved.hostId } ?: continue
            if (host.multiplexer != Host.Multiplexer.None || host.eternalTerminal) open(host, saved)
        }
    }

    /**
     * Returns the host's workspace, connecting a new one if it has none. A new one resumes what the
     * host's saved workspace kept running: its tmux or Rex session, or its Eternal Terminal shells.
     */
    fun open(
        host: Host,
        saved: SavedWorkspace? = savedWorkspaces.value.firstOrNull { it.hostId == host.id }
    ): Workspace {
        workspace(host.id)?.let { return it }
        val child = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext.job))
        val onEnd = { ended: Workspace -> open.update { it - ended } }
        val workspace = when (host.multiplexer) {
            Host.Multiplexer.None -> PlainWorkspace(host, vault, child, network, ::settings, saved, onEnd)
            Host.Multiplexer.Tmux -> TmuxWorkspace(host, vault, child, network, ::settings, saved, onEnd)
            Host.Multiplexer.Rex -> RexWorkspace(host, vault, child, network, ::settings, saved, version, onEnd)
        }
        workspace.onAlert = ::alert
        open.update { it + workspace }
        try {
            context.startForegroundService(Intent(context, SessionService::class.java))
        } catch (refused: ForegroundServiceStartNotAllowedException) {
            // Reopening at launch can finish after the user has left the app. The host connects
            // anyway, and the service starts with the next host opened from the app.
            powerLog.warn("foreground service not allowed to start", refused)
        }
        workspace.start()
        // As if it had been open when the device locked.
        workspace.quiet = quiet()
        if (disconnectDue) workspace.sleep()
        return workspace
    }

    fun disconnect(hostId: String) {
        workspace(hostId)?.disconnect()
    }

    fun disconnectAll() = open.value.forEach { it.disconnect() }

    /** Records that [workspace]'s terminal is on screen, or that none is when null, and clears its alert. */
    fun showing(workspace: Workspace?) {
        showing = workspace
        workspace?.let { alerts.clear(it.host) }
    }

    /** Notifies about [alert] unless its tab is on screen. */
    private fun alert(workspace: Workspace, tab: Tab?, alert: Alert) {
        if (!settings.notifications) return
        if (workspace === showing && (tab == null || tab === workspace.selected)) return
        alerts.post(workspace.host, tab?.title, alert)
    }

    private companion object {
        const val SCREEN_OFF_ALARM = "bektty:screen-off"
    }
}

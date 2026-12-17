package com.bekti.bektty.session

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.provider.Settings.Global
import com.bekti.bektty.data.Settings
import com.bekti.bektty.diag.Logger
import com.bekti.bektty.session.ConnectFailure.Reason
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * BekTTY's own Tailscale node, so hosts on the tailnet are reachable without the Tailscale app's
 * VPN. It runs in user space in libbektty-tailscale.so (native/tailscale) while the setting is on,
 * and joins the tailnet as a device of its own.
 */
object Tailnet {
    private val log = Logger("tailscale")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val library by lazy { runCatching { System.loadLibrary("bektty-tailscale") }.isSuccess }

    @Volatile private var started = false
    private lateinit var connectivity: ConnectivityManager

    // Completes once the setting is read and the node started if it is on, for connections at launch.
    private val ready = CompletableDeferred<Unit>()

    // The loopback ports open now. Stopping the node closes them all.
    private val forwards = MutableStateFlow(emptySet<Int>())

    // Calls to forward() still waiting for the node.
    private val opening = MutableStateFlow(0)

    // True while the screen is off or the device is locked.
    private val locked = MutableStateFlow(false)

    // Once the device has been locked for OFFLINE_DELAY_MS with nothing using the tailnet, the node goes
    // offline and stops waking the device, keeping its sign-in. The delay lets connections that just
    // closed tell their servers. The node comes back on unlock, or when a connection needs it.
    @OptIn(ExperimentalCoroutinesApi::class)
    private val online = combine(locked, forwards, opening) { locked, forwards, opening ->
        !locked || forwards.isNotEmpty() || opening > 0
    }
        .distinctUntilChanged()
        .transformLatest { needed ->
            if (!needed) delay(OFFLINE_DELAY_MS)
            emit(needed)
        }

    /** The node's name when the setting has none: the device's name with "-bektty". */
    var defaultHostname = ""
        private set

    /** The settings the node runs with, as Settings > Tailscale sets them, and whether it is online. */
    private data class Config(
        val on: Boolean,
        val hostname: String,
        val subnetRoutes: Boolean,
        val dns: Boolean,
        val online: Boolean
    )

    /** Starts and stops the node, and applies its settings as they change. Called once, when the app starts. */
    fun start(context: Context, settings: Flow<Settings>) {
        connectivity = context.getSystemService(ConnectivityManager::class.java)
        val dir = File(context.noBackupFilesDir, "tailscale")
        defaultHostname = hostname(Global.getString(context.contentResolver, Global.DEVICE_NAME) ?: Build.MODEL) +
            "-bektty"
        scope.launch {
            combine(settings, online) { settings, online ->
                Config(
                    settings.tailscaleEnabled,
                    settings.tailscaleHostname.ifBlank { defaultHostname },
                    settings.tailscaleSubnetRoutes,
                    settings.tailscaleDns,
                    online
                )
            }
                .distinctUntilChanged()
                .collect { config ->
                    when {
                        config.on && !library -> log.warn("this build has no Tailscale library")

                        config.on -> {
                            if (!started) {
                                dir.mkdirs()
                                started = nativeStart(dir.path, config.hostname)
                                log.info(if (started) "started" else "failed to start")
                            }
                            if (started &&
                                !nativeConfigure(config.hostname, config.subnetRoutes, config.dns, config.online)
                            ) {
                                log.warn("failed to apply the settings")
                            }
                        }

                        started -> {
                            started = false
                            nativeStop()
                            forwards.value = emptySet()
                            log.info("stopped")
                        }
                    }
                    ready.complete(Unit)
                }
        }
    }

    /**
     * [name] as a hostname, the way Tailscale shows it: lowercase letters, digits, and hyphens, such as
     * "pixel-tablet" for "Pixel Tablet".
     */
    fun hostname(name: String): String = name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')

    /** The node's status, read every [POLL_MS] while collected. */
    val status: Flow<TailnetStatus> = flow {
        while (true) {
            emit(if (started) TailnetStatus.parse(nativeStatus()) else TailnetStatus())
            delay(POLL_MS)
        }
    }.flowOn(Dispatchers.IO)

    /** Starts signing in, and returns the URL to open in a browser, or null if that failed. */
    suspend fun login(): String? = withContext(Dispatchers.IO) { if (started) nativeLogin() else null }

    /** Signs the node out of the tailnet. */
    suspend fun logout() {
        withContext(Dispatchers.IO) { if (started) nativeLogout() }
    }

    /**
     * A loopback port that reaches [address]:[port] over the tailnet, or null when Tailscale is off or
     * the tailnet doesn't reach [address] (see native/tailscale/routing). While the node is still
     * connecting, as just after the app starts, this waits for it. Close the port with [closeForward].
     */
    internal suspend fun forward(address: String, port: Int): Int? {
        opening.update { it + 1 }
        try {
            return acquireOnIo({ it?.let(::closeForward) }) { open(address, port) }
        } finally {
            opening.update { it - 1 }
        }
    }

    private suspend fun open(address: String, port: Int): Int? {
        ready.await()
        if (!started) return null
        var state = state()
        withTimeoutOrNull(CONNECT_WAIT_MS) {
            // Stopped means offline while the device was locked, until the node sees it is needed.
            while (state in TailnetStatus.CONNECTING || state == TailnetStatus.STOPPED) {
                delay(POLL_MS / 4)
                state = state()
            }
        }
        when {
            state == TailnetStatus.RUNNING -> Unit

            // Otherwise a tailnet address would time out on the normal network, with no hint why.
            state in TailnetStatus.WAITING && looksLikeTailnet(address) -> throw ConnectFailure(Reason.TailscaleSignIn)

            else -> return null
        }
        val ip = nativeRoute(address, localRoutes()) ?: return null
        return nativeForward(ip, port).takeIf { it > 0 }?.also { local -> forwards.update { it + local } }
    }

    private fun state() = TailnetStatus.parse(nativeStatus()).state

    /** True while [port], from [forward], still reaches the tailnet. */
    internal fun isOpen(port: Int): Boolean = port in forwards.value

    // The routes of the network the device uses, such as its Wi-Fi subnet, except the default route.
    private fun localRoutes(): String {
        val properties = connectivity.getLinkProperties(connectivity.activeNetwork) ?: return ""
        return properties.routes.filterNot { it.isDefaultRoute }.joinToString(" ") { it.destination.toString() }
    }

    internal fun closeForward(port: Int) {
        if (port in forwards.getAndUpdate { it - port }) nativeCloseForward(port)
    }

    /** Called as the device locks and unlocks. */
    internal fun setLocked(locked: Boolean) {
        this.locked.value = locked
    }

    private external fun nativeStart(dir: String, hostname: String): Boolean
    private external fun nativeStop()
    private external fun nativeStatus(): String
    private external fun nativeLogin(): String?
    private external fun nativeConfigure(
        hostname: String,
        subnetRoutes: Boolean,
        dns: Boolean,
        online: Boolean
    ): Boolean
    private external fun nativeLogout(): Boolean

    /** The IP to dial for [address] when the tailnet reaches it, resolved through the tailnet's DNS first. */
    private external fun nativeRoute(address: String, local: String): String?
    private external fun nativeForward(host: String, port: Int): Int
    private external fun nativeCloseForward(port: Int)

    private const val POLL_MS = 2_000L
    private const val CONNECT_WAIT_MS = 10_000L
    private const val OFFLINE_DELAY_MS = 30_000L
}

/**
 * True when [address] can only be a tailnet address: a Tailscale IP (100.64.0.0/10 or
 * fd7a:115c:a1e0::/48) or a MagicDNS name under ts.net. Reads no DNS.
 */
internal fun looksLikeTailnet(address: String): Boolean {
    val name = address.lowercase().trimEnd('.')
    val parts = name.split('.')
    val octets = parts.mapNotNull { part -> part.toIntOrNull()?.takeIf { it in 0..MAX_OCTET } }
    return when {
        parts.size == IPV4_OCTETS && octets.size == IPV4_OCTETS ->
            octets[0] == CGNAT_FIRST && octets[1] and CGNAT_MASK == CGNAT_SECOND

        ':' in name -> name.startsWith("fd7a:115c:a1e0:")

        else -> name.endsWith(".ts.net")
    }
}

private const val IPV4_OCTETS = 4
private const val MAX_OCTET = 255
private const val CGNAT_FIRST = 100
private const val CGNAT_MASK = 0xC0
private const val CGNAT_SECOND = 64

/** What the node reports, as native/tailscale writes it. */
@Serializable
data class TailnetStatus(
    /** Tailscale's backend state, such as NeedsLogin or [RUNNING], or [STOPPED] when the node is off. */
    val state: String = STOPPED,
    /** The signed-in user's login name. */
    val user: String? = null,
    /** This node's tailnet IPv4 address. */
    val address: String? = null,
    /** The node's home relay (DERP) region. */
    val relay: String? = null,
    /** How many other devices the node can see. */
    val peers: Int = 0,
    /** The devices the node is talking to now. */
    val connections: List<Connection> = emptyList()
) {
    /** How the node reaches a device: direct, peer-relay, or relay. */
    @Serializable
    data class Connection(val name: String, val path: String)

    companion object {
        // Tailscale's backend states that BekTTY acts on.
        const val RUNNING = "Running"
        const val STOPPED = "Stopped"
        const val NEEDS_LOGIN = "NeedsLogin"
        const val NEEDS_APPROVAL = "NeedsMachineAuth"

        /** Before the node runs or knows it needs a login. */
        val CONNECTING = setOf("NoState", "Starting")

        /** Waiting for the user to sign in, or for an admin to approve the device. */
        val WAITING = setOf(NEEDS_LOGIN, NEEDS_APPROVAL)

        private val json = Json { ignoreUnknownKeys = true }

        fun parse(text: String): TailnetStatus = json.decodeFromString(text)
    }
}

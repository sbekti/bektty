package com.bekti.bektty.session

import android.content.Context
import android.net.ConnectivityManager
import android.os.Build
import android.provider.Settings.Global
import com.bekti.bektty.data.Settings
import com.bekti.bektty.diag.Logger
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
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
    private val forwards = ConcurrentHashMap.newKeySet<Int>()

    /** The node's name when the setting has none: the device's name with "-bektty". */
    var defaultHostname = ""
        private set

    /**
     * Starts and stops the node as the setting changes, and renames it when its hostname changes.
     * Called once, when the app starts.
     */
    fun start(context: Context, settings: Flow<Settings>) {
        connectivity = context.getSystemService(ConnectivityManager::class.java)
        val dir = File(context.noBackupFilesDir, "tailscale")
        defaultHostname = hostname(Global.getString(context.contentResolver, Global.DEVICE_NAME) ?: Build.MODEL) +
            "-bektty"
        scope.launch {
            settings.map { it.tailscaleEnabled to it.tailscaleHostname.ifBlank { defaultHostname } }
                .distinctUntilChanged()
                .collect { (on, hostname) ->
                    when {
                        on && !library -> log.warn("this build has no Tailscale library")

                        on && started -> {
                            val renamed = nativeSetHostname(hostname)
                            log.info(if (renamed) "hostname changed" else "failed to change the hostname")
                        }

                        on -> {
                            dir.mkdirs()
                            started = nativeStart(dir.path, hostname)
                            log.info(if (started) "started" else "failed to start")
                        }

                        started -> {
                            started = false
                            nativeStop()
                            forwards.clear()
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
     * the tailnet doesn't route [address]. A route of the device's own network that is as specific
     * wins over a subnet route, so a host on the same Wi-Fi stays on the Wi-Fi. While the node is
     * still connecting, as just after the app starts, this waits for it. Close the port with
     * [closeForward].
     */
    internal suspend fun forward(address: String, port: Int): Int? = withContext(Dispatchers.IO) {
        ready.await()
        if (!started) return@withContext null
        val running = withTimeoutOrNull(CONNECT_WAIT_MS) {
            var state = TailnetStatus.parse(nativeStatus()).state
            while (state in CONNECTING) {
                delay(POLL_MS / 4)
                state = TailnetStatus.parse(nativeStatus()).state
            }
            state == TailnetStatus.RUNNING
        } ?: false
        if (!running || !nativeRoutes(address, localRoutes())) return@withContext null
        nativeForward(address, port).takeIf { it > 0 }?.also { forwards += it }
    }

    /** True while [port], from [forward], still reaches the tailnet. */
    internal fun isOpen(port: Int): Boolean = port in forwards

    // The routes of the network the device uses, such as its Wi-Fi subnet, except the default route.
    private fun localRoutes(): String {
        val properties = connectivity.getLinkProperties(connectivity.activeNetwork) ?: return ""
        return properties.routes.filterNot { it.isDefaultRoute }.joinToString(" ") { it.destination.toString() }
    }

    internal fun closeForward(port: Int) {
        if (forwards.remove(port)) nativeCloseForward(port)
    }

    private external fun nativeStart(dir: String, hostname: String): Boolean
    private external fun nativeStop()
    private external fun nativeStatus(): String
    private external fun nativeLogin(): String?
    private external fun nativeSetHostname(hostname: String): Boolean
    private external fun nativeLogout(): Boolean
    private external fun nativeRoutes(address: String, local: String): Boolean
    private external fun nativeForward(host: String, port: Int): Int
    private external fun nativeCloseForward(port: Int)

    private const val POLL_MS = 2_000L
    private const val CONNECT_WAIT_MS = 10_000L

    // Tailscale's backend states before it is running or knows that it needs a login.
    private val CONNECTING = setOf("NoState", "Starting")
}

/** What the node reports, as native/tailscale writes it. */
@Serializable
data class TailnetStatus(
    /** Tailscale's backend state, such as NeedsLogin or [RUNNING], or Stopped when the node is off. */
    val state: String = "Stopped",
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
        const val RUNNING = "Running"
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(text: String): TailnetStatus = json.decodeFromString(text)
    }
}

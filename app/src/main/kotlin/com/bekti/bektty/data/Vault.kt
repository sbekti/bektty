package com.bekti.bektty.data

import android.content.Context
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.dataStoreFile
import com.bekti.bektty.diag.Logger
import com.bekti.bektty.ssh.KeyCodec
import com.bekti.bektty.ssh.ParsedKey
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import org.connectbot.sshlib.SshException

/** Hosts, keys, and known hosts, with their secrets. The single source of truth for saved data. */
class Vault(context: Context) {
    private val store: DataStore<AppData> = DataStoreFactory.create(
        serializer = AppDataSerializer,
        // Starting over beats failing on every launch. The unreadable file is kept for a look later.
        // The error's message is left out of the log because it quotes the file's contents.
        corruptionHandler = ReplaceFileCorruptionHandler { failure ->
            val kept = runCatching {
                context.dataStoreFile(APP_DATA).copyTo(context.dataStoreFile(UNREADABLE_APP_DATA), overwrite = true)
            }
            Logger("data").warn(
                "app data unreadable (${failure.cause?.javaClass?.simpleName}), starting over, copy kept=${kept.isSuccess}"
            )
            AppData()
        },
        produceFile = { context.dataStoreFile(APP_DATA) }
    )
    private val secrets = SecretStore(context)

    val data: Flow<AppData> = store.data
    val settings: Flow<Settings> = data.map { it.settings }.distinctUntilChanged()

    suspend fun updateSettings(change: (Settings) -> Settings) {
        store.updateData { it.copy(settings = change(it.settings)) }
    }

    /**
     * Saves [host]. An empty [password] removes the saved one, and null leaves it as it is, so a password
     * that can't be read just now isn't lost. A host that doesn't sign in with a password keeps none.
     */
    suspend fun saveHost(host: Host, password: String?) {
        withContext(Dispatchers.IO) {
            when {
                host.auth != Host.Auth.Password || password?.isEmpty() == true -> secrets.delete(passwordName(host.id))
                password != null -> secrets.put(passwordName(host.id), password.toByteArray())
            }
        }
        store.updateData { data ->
            val hosts = if (data.hosts.any { it.id == host.id }) {
                // The form doesn't edit port forwards, which the terminal changes, so the saved ones stay.
                data.hosts.map { if (it.id == host.id) host.copy(portForwards = it.portForwards) else it }
            } else {
                data.hosts + host
            }
            data.copy(hosts = hosts)
        }
    }

    /** Changes the port forwards saved for host [hostId]. */
    suspend fun updatePortForwards(hostId: String, change: (List<PortForward>) -> List<PortForward>) {
        store.updateData { data ->
            data.copy(
                hosts = data.hosts.map { host ->
                    if (host.id == hostId) host.copy(portForwards = change(host.portForwards)) else host
                }
            )
        }
    }

    suspend fun deleteHost(id: String) {
        forgetWorkspaces(id)
        store.updateData { data -> data.copy(hosts = data.hosts.filterNot { it.id == id }) }
        withContext(Dispatchers.IO) { secrets.delete(passwordName(id)) }
    }

    suspend fun password(hostId: String): String? = withContext(Dispatchers.IO) {
        secrets.get(passwordName(hostId))?.decodeToString()
    }

    /** Saves the password typed when connecting, if the host still exists. */
    suspend fun savePassword(hostId: String, password: String) {
        if (host(hostId) == null) return
        withContext(Dispatchers.IO) { secrets.put(passwordName(hostId), password.toByteArray()) }
    }

    suspend fun host(id: String): Host? = data.first().hosts.firstOrNull { it.id == id }

    suspend fun generateKey(name: String): SshKey = addKey(
        name,
        withContext(Dispatchers.Default) {
            KeyCodec.generateEd25519()
        }
    )

    /** Imports a private key, normalized to unencrypted OpenSSH format before it is encrypted at rest. */
    suspend fun importKey(name: String, text: String, passphrase: String?): KeyImport {
        if (passphrase.isNullOrEmpty() && KeyCodec.isEncrypted(text)) return KeyImport.NeedsPassphrase
        val parsed = withContext(Dispatchers.Default) {
            try {
                KeyCodec.parse(text, passphrase?.ifEmpty { null })
            } catch (_: SshException) {
                null
            }
        }
        return when {
            parsed != null -> KeyImport.Added(addKey(name, parsed))
            passphrase.isNullOrEmpty() -> KeyImport.Invalid
            else -> KeyImport.WrongPassphrase
        }
    }

    private suspend fun addKey(name: String, key: ParsedKey): SshKey {
        val taken = data.first().keys.map { it.name }.toSet()
        val saved =
            SshKey(name = uniqueName(name.trim(), taken), publicKey = key.publicKey, fingerprint = key.fingerprint)
        withContext(Dispatchers.IO) { secrets.put(privateKeyName(saved.id), key.privateKey.toByteArray()) }
        store.updateData { data -> data.copy(keys = data.keys + saved) }
        return saved
    }

    /** [name], or "[name] 2", "[name] 3", and so on if keys already use it. */
    private fun uniqueName(name: String, taken: Set<String>): String {
        if (name !in taken) return name
        return generateSequence(2) { it + 1 }.map { "$name $it" }.first { it !in taken }
    }

    suspend fun renameKey(id: String, name: String) {
        store.updateData { data ->
            data.copy(keys = data.keys.map { if (it.id == id) it.copy(name = name.trim()) else it })
        }
    }

    /** Deletes a key. Hosts that used it keep key sign-in and ask for a key on the next edit. */
    suspend fun deleteKey(id: String) {
        store.updateData { data ->
            data.copy(
                keys = data.keys.filterNot { it.id == id },
                hosts = data.hosts.map { if (it.keyId == id) it.copy(keyId = null) else it }
            )
        }
        withContext(Dispatchers.IO) { secrets.delete(privateKeyName(id)) }
    }

    suspend fun privateKey(id: String): String? = withContext(Dispatchers.IO) {
        secrets.get(privateKeyName(id))?.decodeToString()
    }

    suspend fun knownHost(address: String, port: Int): KnownHost? =
        data.first().knownHosts.firstOrNull { it.address.equals(address, ignoreCase = true) && it.port == port }

    /** Trusts [host], replacing any key saved for the same address and port. */
    suspend fun trustHost(host: KnownHost) {
        store.updateData { data ->
            data.copy(
                knownHosts =
                    data.knownHosts.filterNot { it.endpoint.equals(host.endpoint, ignoreCase = true) } + host
            )
        }
    }

    suspend fun forgetKnownHost(host: KnownHost) {
        store.updateData { data -> data.copy(knownHosts = data.knownHosts - host) }
    }

    /** Saves [saved] in place of the host's earlier one, with [passkeys] by Eternal Terminal session id. */
    suspend fun saveWorkspace(saved: SavedWorkspace, passkeys: Map<String, String>) {
        withContext(Dispatchers.IO) {
            for ((id, passkey) in passkeys) secrets.put(eternalName(id), passkey.toByteArray())
        }
        var dropped = emptyList<String>()
        store.updateData { data ->
            val earlier = data.savedWorkspaces.firstOrNull { it.hostId == saved.hostId }
            dropped = earlier?.eternal?.values.orEmpty() - saved.eternal.values.toSet()
            data.copy(savedWorkspaces = data.savedWorkspaces.filterNot { it.hostId == saved.hostId } + saved)
        }
        withContext(Dispatchers.IO) { dropped.forEach { secrets.delete(eternalName(it)) } }
    }

    suspend fun eternalPasskey(sessionId: String): String? = withContext(Dispatchers.IO) {
        secrets.get(eternalName(sessionId))?.decodeToString()
    }

    /** Forgets the host's saved workspace, or every saved workspace when [hostId] is null. */
    suspend fun forgetWorkspaces(hostId: String? = null) {
        var forgotten = emptyList<SavedWorkspace>()
        store.updateData { data ->
            val (gone, kept) = data.savedWorkspaces.partition { hostId == null || it.hostId == hostId }
            forgotten = gone
            data.copy(savedWorkspaces = kept)
        }
        withContext(Dispatchers.IO) {
            forgotten.flatMap { it.eternal.values }.forEach { secrets.delete(eternalName(it)) }
        }
    }

    private fun eternalName(sessionId: String) = "eternal-$sessionId"

    private fun passwordName(hostId: String) = "password-$hostId"

    private fun privateKeyName(keyId: String) = "key-$keyId"
}

sealed interface KeyImport {
    data class Added(val key: SshKey) : KeyImport
    data object NeedsPassphrase : KeyImport
    data object WrongPassphrase : KeyImport
    data object Invalid : KeyImport
}

private const val APP_DATA = "app-data.json"
private const val UNREADABLE_APP_DATA = "app-data.unreadable.json"

// Data written by a newer BekTTY still reads: unknown fields are skipped, and unknown choices take
// their defaults.
private val json = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
}

internal object AppDataSerializer : Serializer<AppData> {
    override val defaultValue = AppData()

    override suspend fun readFrom(input: InputStream): AppData = try {
        val data = json.parseToJsonElement(input.readBytes().decodeToString()) as? JsonObject
            ?: throw CorruptionException("App data isn't a JSON object")
        json.decodeFromJsonElement(AppData.serializer(), migrate(data))
    } catch (failure: SerializationException) {
        throw CorruptionException("Unreadable app data", failure)
    }

    /**
     * Updates data saved before hosts chose a multiplexer: `"tmux": true` becomes `"multiplexer": "Tmux"`,
     * and the `tmuxSession` of hosts and saved workspaces becomes `session`.
     */
    private fun migrate(data: JsonObject): JsonObject {
        val hosts = data.objects("hosts").map { host ->
            val tmux = (host["tmux"] as? JsonPrimitive)?.booleanOrNull == true && "multiplexer" !in host
            val chosen = if (tmux) JsonObject(host + ("multiplexer" to JsonPrimitive("Tmux"))) else host
            chosen.renamed("tmuxSession", "session")
        }
        val saved = data.objects("savedWorkspaces").map { it.renamed("tmuxSession", "session") }
        return JsonObject(data + mapOf("hosts" to JsonArray(hosts), "savedWorkspaces" to JsonArray(saved)))
    }

    private fun JsonObject.objects(key: String) = (get(key) as? JsonArray).orEmpty().filterIsInstance<JsonObject>()

    private fun JsonObject.renamed(from: String, to: String) =
        if (from in this && to !in this) JsonObject(this - from + (to to getValue(from))) else this

    override suspend fun writeTo(t: AppData, output: OutputStream) {
        output.write(json.encodeToString(AppData.serializer(), t).encodeToByteArray())
    }
}

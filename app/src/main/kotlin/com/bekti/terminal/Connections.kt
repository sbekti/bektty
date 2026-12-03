package com.bekti.terminal

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.connectbot.sshlib.AuthResult
import org.connectbot.sshlib.ConnectResult
import org.connectbot.sshlib.HostKeyVerifier
import org.connectbot.sshlib.KeyboardInteractiveCallback
import org.connectbot.sshlib.PublicKey
import org.connectbot.sshlib.SshClient
import org.connectbot.sshlib.SshSession
import org.conscrypt.Conscrypt
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Security
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class Host(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val address: String,
    val user: String,
    val port: Int = 22,
    val workspace: String = "coding",
    val eternal: Boolean = false,
    val eternalPort: Int = 2022,
    val credentialId: String? = null,
    val tmuxIntegration: Boolean = false,
)

data class SshCredential(val id: String = UUID.randomUUID().toString(), val label: String)

class HostStore(context: Context, preferenceName: String = "workspace") {
    private val data = context.getSharedPreferences(preferenceName, Context.MODE_PRIVATE)

    init {
        val savedHosts = JSONArray(data.getString("hosts", "[]"))
        val savedKeys = JSONArray(data.getString("sshCredentials", "[]"))
        var changed = false
        for (index in 0 until savedHosts.length()) {
            val host = savedHosts.getJSONObject(index)
            if (!host.optBoolean("hasKey")) continue
            val id = host.getString("id")
            if (data.contains("key:$id")) {
                savedKeys.put(JSONObject().put("id", id).put("label", host.getString("label")))
                host.put("credentialId", id)
            }
            host.remove("hasKey")
            changed = true
        }
        if (changed) data.edit().putString("hosts", savedHosts.toString())
            .putString("sshCredentials", savedKeys.toString()).apply()
        if (!data.getBoolean("singleShortcutDefaultsApplied", false)) clearShortcuts()
    }

    fun hosts(): List<Host> {
        val array = JSONArray(data.getString("hosts", "[]"))
        return List(array.length()) { index ->
            val row = array.getJSONObject(index)
            Host(row.getString("id"), row.getString("label"), row.getString("address"),
                row.getString("user"), row.getInt("port"), row.getString("workspace"),
                row.optBoolean("eternal"), row.optInt("eternalPort", 2022), row.optString("credentialId").ifBlank { null },
                row.optBoolean("tmuxIntegration", true))
        }
    }

    @Synchronized
    fun save(hosts: List<Host>, passwordHost: Host? = null, password: String? = null) {
        val previous = hosts().associateBy(Host::id)
        val current = hosts.associateBy(Host::id)
        val edit = data.edit().putString("hosts", encodeHosts(hosts))
        previous.values.forEach { host ->
            if (current[host.id]?.passwordIdentity() != host.passwordIdentity()) edit.remove("password:${host.id}")
        }
        if (passwordHost != null && password != null) {
            if (password.isEmpty()) edit.remove("password:${passwordHost.id}")
            else edit.putString("password:${passwordHost.id}", encryptPassword(passwordHost, password))
        }
        edit.apply()
    }

    private fun encodeHosts(hosts: List<Host>): String = JSONArray().apply {
        hosts.forEach { host ->
            put(JSONObject().put("id", host.id).put("label", host.label)
                .put("address", host.address).put("user", host.user).put("port", host.port)
                .put("workspace", host.workspace).put("eternal", host.eternal)
                .put("eternalPort", host.eternalPort).put("credentialId", host.credentialId)
                .put("tmuxIntegration", host.tmuxIntegration))
        }
    }.toString()

    fun credentials(): List<SshCredential> {
        val array = JSONArray(data.getString("sshCredentials", "[]"))
        return List(array.length()) { index ->
            val row = array.getJSONObject(index)
            SshCredential(row.getString("id"), row.getString("label"))
        }
    }

    private fun encodeCredentials(keys: List<SshCredential>): String = JSONArray().apply {
        keys.forEach { put(JSONObject().put("id", it.id).put("label", it.label)) }
    }.toString()

    fun getValue(name: String): String? = data.getString(name, null)
    fun putValue(name: String, value: String?) { data.edit().putString(name, value).apply() }

    fun clearShortcuts() {
        val edit = data.edit().putBoolean("singleShortcutDefaultsApplied", true)
        data.all.keys.filter { it.startsWith("shortcut:") }.forEach { edit.remove(it) }
        edit.apply()
    }

    private fun Host.passwordIdentity() = JSONArray(listOf(id, address.lowercase(), port, user)).toString()

    fun hasPassword(host: Host): Boolean = data.contains("password:${host.id}")

    private fun encryptPassword(host: Host, password: String): String {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey("saved-ssh-passwords"))
        cipher.updateAAD(host.passwordIdentity().toByteArray())
        val bytes = password.toByteArray()
        return try {
            Base64.encodeToString(cipher.iv + cipher.doFinal(bytes), Base64.NO_WRAP)
        } finally {
            bytes.fill(0)
        }
    }

    fun password(host: Host): String? {
        val stored = getValue("password:${host.id}") ?: return null
        return try {
            val bytes = Base64.decode(stored, Base64.DEFAULT)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey("saved-ssh-passwords"), GCMParameterSpec(128, bytes, 0, 12))
            cipher.updateAAD(host.passwordIdentity().toByteArray())
            val plain = cipher.doFinal(bytes, 12, bytes.size - 12)
            try { plain.toString(Charsets.UTF_8) } finally { plain.fill(0) }
        } catch (_: java.security.GeneralSecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    @Synchronized
    fun rememberPassword(host: Host, password: String) {
        if (hosts().none { it.passwordIdentity() == host.passwordIdentity() }) return
        putValue("password:${host.id}", encryptPassword(host, password))
    }

    @Synchronized
    fun rejectPassword(host: Host, password: String) {
        if (password(host) == password) putValue("password:${host.id}", null)
    }

    private fun secretKey(alias: String = "imported-ssh-keys"): SecretKey = synchronized(keyLock) {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
        ).run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }

    @Synchronized
    fun importKey(credential: SshCredential, bytes: ByteArray, replacing: Boolean = false) {
        require(runCatching { encryptedOpenSshKey(bytes) }.isSuccess) {
            "Use an OpenSSH private key."
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey())
        cipher.updateAAD(credential.id.toByteArray())
        val keys = credentials()
        val existing = keys.any { it.id == credential.id }
        check(!replacing || existing) { "This SSH key was removed." }
        val updated = if (existing) keys else keys + credential
        data.edit().putString("key:${credential.id}", Base64.encodeToString(cipher.iv + cipher.doFinal(bytes), Base64.NO_WRAP))
            .putString("sshCredentials", encodeCredentials(updated)).apply()
    }

    @Synchronized
    fun renameCredential(credential: SshCredential) {
        data.edit().putString("sshCredentials", encodeCredentials(credentials().map {
            if (it.id == credential.id) credential else it
        })).apply()
    }

    @Synchronized
    fun removeCredential(id: String, hosts: List<Host>) {
        data.edit().remove("key:$id").putString("hosts", encodeHosts(hosts))
            .putString("sshCredentials", encodeCredentials(credentials().filterNot { it.id == id })).apply()
    }

    fun privateKey(id: String): ByteArray? {
        val bytes = getValue("key:$id")?.let { Base64.decode(it, Base64.DEFAULT) } ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, bytes, 0, 12))
        cipher.updateAAD(id.toByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12)
    }

    companion object { private val keyLock = Any() }
}

private fun encryptedOpenSshKey(bytes: ByteArray): Boolean {
    val header = "-----BEGIN OPENSSH PRIVATE KEY-----".toByteArray()
    val footer = "-----END OPENSSH PRIVATE KEY-----".toByteArray()
    val end = bytes.indexOfLast { !it.toInt().toChar().isWhitespace() } + 1
    val footerStart = end - footer.size
    require(footerStart > header.size && header.indices.all { bytes[it] == header[it] } &&
        footer.indices.all { bytes[footerStart + it] == footer[it] })
    val body = Base64.decode(bytes, header.size, footerStart - header.size, Base64.DEFAULT)
    return try {
        val magic = "openssh-key-v1\u0000".toByteArray()
        require(body.size >= magic.size + Int.SIZE_BYTES && magic.indices.all { body[it] == magic[it] })
        val length = ByteBuffer.wrap(body, magic.size, Int.SIZE_BYTES).int
        val start = magic.size + Int.SIZE_BYTES
        require(length in 1..128 && length <= body.size - start)
        val none = "none".toByteArray()
        length != none.size || none.indices.any { body[start + it] != none[it] }
    } finally {
        body.fill(0)
    }
}

class PasswordResponse(val value: String, val remember: Boolean)

interface ConnectionPrompts {
    suspend fun confirm(title: String, detail: String, action: String): Boolean
    suspend fun ask(title: String, detail: String, secret: Boolean = true): String?
    suspend fun askPassword(host: Host): PasswordResponse? =
        ask("SSH password", "${host.user}@${host.address}")?.let { PasswordResponse(it, false) }
    fun passwordSaveFailed() {}
}

// ConnectBot's Android build uses Conscrypt for raw Ed25519 keys and signatures.
private val sshProviderInstalled by lazy {
    Conscrypt.checkAvailability()
    val provider = Conscrypt.newProvider()
    Security.getProvider(provider.name) != null || Security.insertProviderAt(provider, 1) > 0
}

suspend fun sshConnect(host: Host, store: HostStore, prompts: ConnectionPrompts): SshClient = withContext(Dispatchers.IO) {
    check(sshProviderInstalled) { "Could not initialize the SSH cryptography provider." }
    val keyName = "fingerprint:${host.address.lowercase()}:${host.port}"
    val verifier = object : HostKeyVerifier {
        override suspend fun verify(key: PublicKey): Boolean {
            val digest = MessageDigest.getInstance("SHA-256").digest(key.encoded)
            val fingerprint = "SHA256:" + Base64.encodeToString(digest, Base64.NO_WRAP or Base64.NO_PADDING)
            val trusted = store.getValue(keyName)
            if (trusted == fingerprint) return true
            if (trusted != null) {
                prompts.confirm("Host key changed",
                    "${host.address} presented ${key.type} $fingerprint. Previously trusted: $trusted. Verify this change independently before clearing the saved key.", "OK")
                return false
            }
            if (!prompts.confirm("Trust this host?", "${host.address}:${host.port}\n${key.type} $fingerprint", "Trust and connect")) return false
            store.putValue(keyName, fingerprint)
            return true
        }
    }
    val applicationPrompts = prompts
    val client = SshClient(host.address, port = host.port, hostKeyVerifier = verifier)
    try {
        when (val result = client.connect()) {
            ConnectResult.Success -> Unit
            is ConnectResult.HostKeyRejected -> error("The host key was not accepted.")
            is ConnectResult.AlgorithmMismatch -> error("SSH algorithms did not match. " + result.message)
            is ConnectResult.TransportError -> error("SSH transport failed. " + (result.cause.message ?: result.cause.javaClass.simpleName))
            is ConnectResult.ProtocolError -> error("SSH negotiation failed. " + result.message)
        }
        host.credentialId?.let { id ->
            val key = checkNotNull(store.privateKey(id)) { "Assign an SSH key to this host in Settings." }
            try {
                val encrypted = encryptedOpenSshKey(key)
                val passphrase = if (encrypted) prompts.ask("Key passphrase", host.label) else null
                if ((!encrypted || passphrase != null) &&
                    client.authenticatePublicKey(host.user, key, passphrase) is AuthResult.Success) return@withContext client
            } finally {
                key.fill(0)
            }
        }
        store.password(host)?.let { password ->
            when (val result = client.authenticatePassword(host.user, password)) {
                is AuthResult.Success -> return@withContext client
                is AuthResult.Failure -> if ("password" in result.allowedMethods) store.rejectPassword(host, password)
                is AuthResult.Error -> Unit
            }
        }
        val result = client.authenticateKeyboardInteractive(host.user, object : KeyboardInteractiveCallback {
            override suspend fun onInfoRequest(
                name: String,
                instruction: String,
                prompts: List<KeyboardInteractiveCallback.Prompt>,
                respond: suspend (List<String>) -> Unit,
            ) {
                val answers = prompts.map { question ->
                    applicationPrompts.ask(name.ifBlank { "SSH verification" },
                        listOf(instruction, question.text).filter { it.isNotBlank() }.joinToString("\n"), !question.echo)
                        ?: error("SSH verification canceled.")
                }
                respond(answers)
            }
        })
        if (result is AuthResult.Success) return@withContext client
        val password = prompts.askPassword(host) ?: error("SSH authentication canceled.")
        check(client.authenticatePassword(host.user, password.value) is AuthResult.Success) {
            "SSH authentication did not complete."
        }
        if (password.remember) runCatching { store.rememberPassword(host, password.value) }
            .onFailure { prompts.passwordSaveFailed() }
        return@withContext client
    } catch (failure: Throwable) {
        withContext(NonCancellable) { client.disconnect() }
        throw failure
    }
}

interface TerminalStream {
    suspend fun read(): ByteArray?
    suspend fun write(bytes: ByteArray)
    suspend fun resize(columns: Int, rows: Int)
    fun abort()
    suspend fun close()
}

class SshStream(private val client: SshClient, private val session: SshSession) : TerminalStream {
    override suspend fun read(): ByteArray? = session.read()
    override suspend fun write(bytes: ByteArray) = session.write(bytes)
    override suspend fun resize(columns: Int, rows: Int) { session.resizeTerminal(columns, rows, 0, 0) }
    override fun abort() = session.close()
    override suspend fun close() { abort(); client.disconnect() }
}

fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

package com.bekti.bektty.session

import com.bekti.bektty.data.Host
import com.bekti.bektty.data.SshKey
import com.bekti.bektty.data.Vault
import java.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.connectbot.sshlib.AgentIdentity
import org.connectbot.sshlib.AgentProvider
import org.connectbot.sshlib.AgentResult
import org.connectbot.sshlib.AgentSignatureFlags
import org.connectbot.sshlib.AgentSigningContext
import org.connectbot.sshlib.SshSigning

/**
 * Signs for programs on the server with this device's keys, as `ssh -A` forwards an agent, so git
 * and ssh there can use them. Which keys it offers and when it asks follow the host's settings.
 * One agent serves one workspace, so approving a key once covers that key for the session.
 */
internal class Agent(private val host: Host, private val vault: Vault, private val prompts: Asker) : AgentProvider {
    private val approved = mutableSetOf<String>()

    // One question at a time, so requests for the same key wait for its answer instead of asking again.
    private val asking = Mutex()

    override suspend fun getIdentities(): AgentResult<List<AgentIdentity>> =
        AgentResult.Success(keys().map { AgentIdentity(blob(it), it.name) })

    override suspend fun signData(context: AgentSigningContext): AgentResult<ByteArray> {
        val key = keys().firstOrNull { blob(it).contentEquals(context.publicKeyBlob) }
            ?: return AgentResult.Failure("No such key")
        if (!allowed(key)) return AgentResult.Failure("Declined")
        val private = vault.privateKey(key.id) ?: return AgentResult.Failure("The key was deleted")
        return try {
            val signature = withContext(Dispatchers.Default) {
                SshSigning.sign(signatureAlgorithm(key.algorithm, context.flags), private, null, context.dataToSign)
            }
            AgentResult.Success(signature)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            AgentResult.Failure(error.message ?: "Signing failed", error)
        }
    }

    private suspend fun keys(): List<SshKey> {
        val all = vault.data.first().keys
        return when (host.agentKeys) {
            Host.AgentKeys.ThisKey -> all.filter { it.id == host.keyId }
            Host.AgentKeys.AllKeys -> all
        }
    }

    private suspend fun allowed(key: SshKey): Boolean {
        val ask = suspend { prompts.ask(Prompt.UseKey(host.displayName, key.name)) != null }
        return when (host.agentApproval) {
            Host.AgentApproval.Auto -> true

            Host.AgentApproval.Session -> asking.withLock {
                key.id in approved || ask().also { if (it) approved += key.id }
            }

            Host.AgentApproval.Ask -> ask()
        }
    }

    private companion object {
        fun blob(key: SshKey): ByteArray = Base64.getDecoder().decode(key.publicKey.substringAfter(' '))
    }
}

/** The signature algorithm for a key of [keyType], with RSA's SHA-2 variants when the server asks for them. */
internal fun signatureAlgorithm(keyType: String, flags: Int): String = when {
    keyType != "ssh-rsa" -> keyType
    flags and AgentSignatureFlags.RSA_SHA2_512 != 0 -> "rsa-sha2-512"
    flags and AgentSignatureFlags.RSA_SHA2_256 != 0 -> "rsa-sha2-256"
    else -> keyType
}

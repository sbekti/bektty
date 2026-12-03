package com.bekti.bektty.ssh

import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import org.connectbot.sshlib.KeyFingerprint
import org.connectbot.sshlib.SshKeys
import org.connectbot.sshlib.SshSigning

/** A private key normalized to unencrypted OpenSSH format, with its public half. */
class ParsedKey(
    val privateKey: String,
    /** Algorithm and base64 blob, as in authorized_keys. */
    val publicKey: String,
    val fingerprint: String
)

/** Reads, generates, and normalizes SSH private keys. */
object KeyCodec {
    /** Generates an Ed25519 key, the default OpenSSH has used since 9.5. */
    fun generateEd25519(random: SecureRandom = SecureRandom()): ParsedKey {
        val seed = ByteArray(ED25519_SEED_BYTES).also(random::nextBytes)
        val pkcs8 = ED25519_PKCS8_PREFIX + seed
        seed.fill(0)
        val pem = "-----BEGIN PRIVATE KEY-----\n${Base64.getMimeEncoder().encodeToString(pkcs8)}\n" +
            "-----END PRIVATE KEY-----\n"
        pkcs8.fill(0)
        return parse(pem)
    }

    /**
     * Parses an OpenSSH or PEM private key. Throws [org.connectbot.sshlib.SshException]
     * if the format is unknown or the passphrase is wrong.
     */
    fun parse(text: String, passphrase: String? = null): ParsedKey {
        val pair = SshKeys.decodePemPrivateKey(text.trim(), passphrase)
        val public = SshSigning.encodePublicKey(pair)
        return ParsedKey(
            privateKey = SshKeys.encodeOpenSshPrivateKey(pair),
            publicKey = "${public.algorithmName} ${Base64.getEncoder().encodeToString(public.publicKeyBlob)}",
            fingerprint = KeyFingerprint.sha256(public.publicKeyBlob)
        )
    }

    /** True if the key needs a passphrase. Recognizes OpenSSH, legacy PEM, and PKCS#8. */
    fun isEncrypted(text: String): Boolean {
        val trimmed = text.trim()
        if ("Proc-Type: 4,ENCRYPTED" in trimmed || trimmed.startsWith("-----BEGIN ENCRYPTED PRIVATE KEY-----")) {
            return true
        }
        val body = trimmed.removePrefix(OPENSSH_BEGIN).takeIf { it != trimmed }
            ?.substringBefore(OPENSSH_END)
            ?.filterNot(Char::isWhitespace)
            ?: return false
        val bytes = runCatching { Base64.getDecoder().decode(body) }.getOrNull() ?: return false
        if (bytes.size < OPENSSH_MAGIC.size + Int.SIZE_BYTES ||
            !bytes.copyOfRange(0, OPENSSH_MAGIC.size).contentEquals(OPENSSH_MAGIC)
        ) {
            return false
        }
        val buffer = ByteBuffer.wrap(bytes, OPENSSH_MAGIC.size, bytes.size - OPENSSH_MAGIC.size)
        val length = buffer.int
        if (length !in 1..buffer.remaining()) return false
        val cipher = ByteArray(length).also(buffer::get).decodeToString()
        return cipher != "none"
    }

    private const val ED25519_SEED_BYTES = 32

    /** DER prefix of a PKCS#8 Ed25519 private key (RFC 8410), followed by the 32-byte seed. */
    private val ED25519_PKCS8_PREFIX = byteArrayOf(
        0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06,
        0x03, 0x2b, 0x65, 0x70, 0x04, 0x22, 0x04, 0x20
    )
    private const val OPENSSH_BEGIN = "-----BEGIN OPENSSH PRIVATE KEY-----"
    private const val OPENSSH_END = "-----END OPENSSH PRIVATE KEY-----"
    private val OPENSSH_MAGIC = "openssh-key-v1\u0000".toByteArray()
}

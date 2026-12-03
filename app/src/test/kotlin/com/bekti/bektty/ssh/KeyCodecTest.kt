package com.bekti.bektty.ssh

import java.io.File
import org.connectbot.sshlib.SshException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Checks keys against OpenSSH's own ssh-keygen, when it is installed. */
class KeyCodecTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun generatedKeyMatchesSshKeygen() {
        val key = KeyCodec.generateEd25519()
        val file = privateKeyFile(key.privateKey)

        assertTrue(key.publicKey.startsWith("ssh-ed25519 "))
        assertEquals(key.publicKey, publicPart(sshKeygen("-y", "-f", file.path)))
        assertEquals(key.fingerprint, sshKeygen("-l", "-f", file.path).split(' ')[1])
        assertFalse(KeyCodec.isEncrypted(key.privateKey))
    }

    @Test
    fun parsesKeysFromSshKeygen() {
        for (type in listOf("ed25519", "ecdsa", "rsa")) {
            val file = File(folder.root, type)
            sshKeygen("-t", type, "-N", "", "-C", "test", "-f", file.path)

            val key = KeyCodec.parse(file.readText())

            assertEquals(publicPart(File("${file.path}.pub").readText()), key.publicKey)
        }
    }

    @Test
    fun parsesEncryptedKeyWithPassphrase() {
        val file = File(folder.root, "encrypted")
        sshKeygen("-t", "ed25519", "-N", "correct horse", "-C", "test", "-f", file.path)
        val text = file.readText()

        assertTrue(KeyCodec.isEncrypted(text))
        assertThrows(SshException::class.java) { KeyCodec.parse(text, "wrong") }
        val key = KeyCodec.parse(text, "correct horse")
        assertEquals(publicPart(File("${file.path}.pub").readText()), key.publicKey)
        assertFalse(KeyCodec.isEncrypted(key.privateKey))
    }

    @Test
    fun rejectsText() {
        assertFalse(KeyCodec.isEncrypted("not a key"))
        assertThrows(SshException::class.java) { KeyCodec.parse("not a key") }
    }

    private fun privateKeyFile(text: String) = folder.newFile().apply {
        writeText(text)
        setReadable(false, false)
        setReadable(true, true)
    }

    /** The algorithm and key of an authorized_keys line, without its comment. */
    private fun publicPart(line: String) = line.trim().split(' ').take(2).joinToString(" ")

    private fun sshKeygen(vararg args: String): String {
        assumeTrue("ssh-keygen is not installed", File("/usr/bin/ssh-keygen").canExecute())
        val process = ProcessBuilder("ssh-keygen", "-q", *args).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        check(process.waitFor() == 0) { output }
        return output
    }
}

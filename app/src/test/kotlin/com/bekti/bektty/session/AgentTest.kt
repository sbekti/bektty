package com.bekti.bektty.session

import org.connectbot.sshlib.AgentSignatureFlags
import org.junit.Assert.assertEquals
import org.junit.Test

class AgentTest {
    @Test fun signsRsaWithTheSha2VariantTheServerAsksFor() {
        assertEquals("rsa-sha2-512", signatureAlgorithm("ssh-rsa", AgentSignatureFlags.RSA_SHA2_512))
        assertEquals("rsa-sha2-256", signatureAlgorithm("ssh-rsa", AgentSignatureFlags.RSA_SHA2_256))
        assertEquals("ssh-rsa", signatureAlgorithm("ssh-rsa", 0))
        assertEquals("ssh-ed25519", signatureAlgorithm("ssh-ed25519", AgentSignatureFlags.RSA_SHA2_512))
    }
}

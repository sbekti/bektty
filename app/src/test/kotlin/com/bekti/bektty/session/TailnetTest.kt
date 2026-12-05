package com.bekti.bektty.session

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TailnetTest {
    @Test fun recognizesTailnetAddresses() {
        listOf("100.64.0.1", "100.127.255.254", "fd7a:115c:a1e0::1", "FD7A:115C:A1E0:AB12::9", "server.example.ts.net")
            .forEach { assertTrue(it, looksLikeTailnet(it)) }
    }

    @Test fun leavesOtherAddressesAlone() {
        listOf("100.63.255.255", "100.128.0.1", "10.0.0.1", "300.64.0.1", "fd00::1", "server", "example.com", "ts.net")
            .forEach { assertFalse(it, looksLikeTailnet(it)) }
    }
}

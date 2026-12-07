package com.bekti.bektty.session

import com.bekti.bektty.data.PortForward
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PortsTest {
    @Test fun readsSsOutput() {
        val output = """
            LISTEN 0      511    127.0.0.1:8080  0.0.0.0:* users:(("node",pid=993,fd=22))
            LISTEN 0      128      0.0.0.0:22    0.0.0.0:*
            LISTEN 0      4096           *:3000        *:*
            LISTEN 0      4096       [::1]:5432     [::]:* users:(("postgres",pid=7,fd=5))
            LISTEN 0      4096   127.0.0.53%lo:53  0.0.0.0:*
        """.trimIndent()
        assertEquals(
            listOf(
                ListeningPort(53, "127.0.0.53", null),
                ListeningPort(3000, "*", null),
                ListeningPort(5432, "::1", "postgres"),
                ListeningPort(8080, "127.0.0.1", "node")
            ),
            parseListeningPorts(output)
        )
    }

    @Test fun readsMacNetstatOutput() {
        val output = """
            Active Internet connections (including servers)
            Proto Recv-Q Send-Q  Local Address          Foreign Address        (state)
            tcp4       0      0  192.168.1.5.52344      17.57.146.20.5223      ESTABLISHED
            tcp46      0      0  *.3000                 *.*                    LISTEN
            tcp4       0      0  127.0.0.1.8080         *.*                    LISTEN
            tcp4       0      0  *.22                   *.*                    LISTEN
        """.trimIndent()
        assertEquals(
            listOf(ListeningPort(3000, "*", null), ListeningPort(8080, "127.0.0.1", null)),
            parseListeningPorts(output)
        )
    }

    @Test fun keepsOnePortListenedOnTwice() {
        val output = """
            LISTEN 0 511 0.0.0.0:3000 0.0.0.0:*
            LISTEN 0 511    [::]:3000    [::]:* users:(("vite",pid=1,fd=2))
        """.trimIndent()
        assertEquals(listOf(ListeningPort(3000, "::", "vite")), parseListeningPorts(output))
    }

    @Test fun reachesWildcardsThroughLoopback() {
        assertEquals("127.0.0.1", ListeningPort(3000, "*", null).target)
        assertEquals("127.0.0.1", ListeningPort(3000, "0.0.0.0", null).target)
        assertEquals("::1", ListeningPort(3000, "::1", null).target)
        assertEquals("10.0.0.5", ListeningPort(3000, "10.0.0.5", null).target)
    }

    @Test fun readsTypedForwards() {
        assertEquals(PortForward(5432, "127.0.0.1"), parsePortForward("5432"))
        assertEquals(PortForward(5432, "db.internal"), parsePortForward("db.internal:5432"))
        assertEquals(PortForward(5432, "fd00::5"), parsePortForward("[fd00::5]:5432"))
    }

    @Test fun rejectsOtherText() {
        assertNull(parsePortForward(""))
        assertNull(parsePortForward("vite"))
        assertNull(parsePortForward("0"))
        assertNull(parsePortForward("65536"))
        assertNull(parsePortForward(":5432"))
        assertNull(parsePortForward("db internal:5432"))
        assertNull(parsePortForward("fd00::5:5432"))
    }

    @Test fun countsEveryLoopbackAddressAsTheServer() {
        assertTrue(sameHost("127.0.0.1", "::1"))
        assertTrue(sameHost("localhost", "127.0.0.1"))
        assertFalse(sameHost("127.0.0.1", "db.internal"))
        assertEquals("5432", portAddress(5432, "::1"))
        assertEquals("db.internal:5432", portAddress(5432, "db.internal"))
        assertEquals("[fd00::5]:5432", portAddress(5432, "fd00::5"))
    }

    @Test fun readsServerPortFromLocalLinks() {
        assertEquals(5173, serverPort("http://localhost:5173/"))
        assertEquals(8443, serverPort("https://127.0.0.1:8443/app?q=1"))
        assertEquals(3000, serverPort("HTTP://LOCALHOST:3000"))
    }

    @Test fun leavesOtherLinksAlone() {
        assertNull(serverPort("http://localhost/"))
        assertNull(serverPort("http://example.com:8080/"))
        assertNull(serverPort("http://0.0.0.0:3000/"))
        assertNull(serverPort("ftp://localhost:21/"))
        assertNull(serverPort("file:///tmp/a.txt"))
        assertNull(serverPort("http://localhost:3000/a b"))
    }

    @Test fun changesOnlyThePort() {
        assertEquals("http://localhost:41234/a?b=c#d", withPort("http://localhost:5173/a?b=c#d", 41234))
        assertEquals(
            "http://localhost:41234/?next=http://localhost:5173/",
            withPort("http://localhost:5173/?next=http://localhost:5173/", 41234)
        )
        assertEquals("https://127.0.0.1:50000", withPort("https://127.0.0.1:8443", 50000))
    }
}

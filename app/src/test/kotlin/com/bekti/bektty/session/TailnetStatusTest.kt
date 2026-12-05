package com.bekti.bektty.session

import org.junit.Assert.assertEquals
import org.junit.Test

class TailnetStatusTest {
    @Test fun readsARunningNode() {
        val text = """
            {"state":"Running","user":"user@example.com","address":"100.64.0.1","relay":"nyc","peers":3,
             "connections":[{"name":"server","path":"direct"},{"name":"laptop","path":"relay"}],"later":true}
        """.trimIndent()
        assertEquals(
            TailnetStatus(
                state = TailnetStatus.RUNNING,
                user = "user@example.com",
                address = "100.64.0.1",
                relay = "nyc",
                peers = 3,
                connections = listOf(
                    TailnetStatus.Connection("server", "direct"),
                    TailnetStatus.Connection("laptop", "relay")
                )
            ),
            TailnetStatus.parse(text)
        )
    }

    @Test fun readsANodeThatNeedsALogin() {
        val status = TailnetStatus.parse(
            """{"state":"NeedsLogin","peers":0}"""
        )
        assertEquals(TailnetStatus.NEEDS_LOGIN, status.state)
        assertEquals(emptyList<TailnetStatus.Connection>(), status.connections)
    }
}

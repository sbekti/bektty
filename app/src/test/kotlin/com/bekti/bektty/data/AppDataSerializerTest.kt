package com.bekti.bektty.data

import androidx.datastore.core.CorruptionException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class AppDataSerializerTest {
    private suspend fun read(text: String) = AppDataSerializer.readFrom(text.byteInputStream())

    @Test fun readsChoicesAndFieldsANewerVersionAddedAsDefaults() = runTest {
        val data = read(
            """{"settings":{"theme":"Sepia","fontSize":15,"newSetting":true},""" +
                """"hosts":[{"id":"h","address":"example.com","auth":"Passkey"}]}"""
        )
        assertEquals(Settings.AppTheme.System, data.settings.theme)
        assertEquals(15, data.settings.fontSize)
        assertEquals(Host.Auth.Password, data.hosts.single().auth)
        assertEquals("example.com", data.hosts.single().address)
    }

    @Test fun movesTmuxHostsAndSavedSessionsToTheMultiplexerChoice() = runTest {
        val data = read(
            """{"hosts":[{"id":"t","tmux":true,"tmuxSession":"work"},{"id":"p","tmux":false}],""" +
                """"savedWorkspaces":[{"hostId":"t","tmuxSession":"work"}]}"""
        )
        assertEquals(Host.Multiplexer.Tmux, data.hosts[0].multiplexer)
        assertEquals("work", data.hosts[0].session)
        assertEquals(Host.Multiplexer.None, data.hosts[1].multiplexer)
        assertEquals(Host.DEFAULT_SESSION, data.hosts[1].session)
        assertEquals("work", data.savedWorkspaces.single().session)
    }

    @Test(expected = CorruptionException::class)
    fun reportsATruncatedFileAsCorrupt() = runTest {
        read("""{"settings":{"theme":""")
    }
}

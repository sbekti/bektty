package com.bekti.bektty.session

import java.time.LocalDateTime
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class UploadsTest {
    private val time = LocalDateTime.of(2026, 12, 3, 15, 30, 12, 482_000_000)

    @Test fun namesUploadsByTimeThenTheirOwnName() {
        assertEquals("2026-12-03-153012-482-screenshot.png", Uploads.name(time, "screenshot.png"))
        assertEquals("2026-12-03-153012-482-my-report-v2.pdf", Uploads.name(time, "my report (v2).pdf"))
        assertEquals("2026-12-03-153012-482", Uploads.name(time, ""))
    }

    @Test fun resolvesTheFolderAgainstHome() {
        assertEquals("/tmp", Uploads.resolve("/tmp/", "/home/me"))
        assertEquals("/home/me", Uploads.resolve("~", "/home/me"))
        assertEquals("/home/me/pastes", Uploads.resolve("~/pastes", "/home/me"))
        assertEquals("/home/me/pastes", Uploads.resolve("pastes", "/home/me"))
    }

    @Test fun resolvesARelativePathFromTheFolderGiven() {
        assertEquals("/srv/app/out/a.png", Uploads.resolve("out/a.png", "/home/me", "/srv/app"))
        assertEquals("/a.png", Uploads.resolve("a.png", "/home/me", "/"))
        assertEquals("/home/me/a.png", Uploads.resolve("~/a.png", "/home/me", "/srv/app"))
        assertEquals("/tmp/a.png", Uploads.resolve("/tmp/a.png", "/home/me", "/srv/app"))
    }

    @Test fun uploadsAReplacementToAHiddenFileBesideTheOriginal() {
        assertEquals("/srv/app/.config.json.bektty-00beef", Uploads.temporary("/srv/app/config.json", 0xbeef))
        assertEquals("/.a.bektty-000001", Uploads.temporary("/a", 1))
    }

    @Test fun quotesPathsThatAShellWouldSplit() {
        assertEquals("/tmp/a.png", Uploads.quote("/tmp/a.png"))
        assertEquals("'/home/my files/a.png'", Uploads.quote("/home/my files/a.png"))
        assertEquals("'/home/it'\\''s/a.png'", Uploads.quote("/home/it's/a.png"))
    }

    private val home = "/home/me"
    private val server = mapOf(
        "/" to ServerEntry.Folder,
        "/home/me" to ServerEntry.Folder,
        "/home/me/notes" to ServerEntry.Folder,
        "/home/me/notes/a.png" to ServerEntry.File
    )

    private fun destination(typed: String) =
        runBlocking { Uploads.destination(typed, "a.png", home) { server[it] ?: ServerEntry.Missing } }

    @Test fun putsTheFileInAFolderUnderItsOwnName() {
        assertEquals("/home/me/a.png", destination("~"))
        assertEquals("/home/me/notes/a.png", destination("notes"))
        assertEquals("/home/me/notes/a.png", destination("~/notes/"))
        assertEquals("/a.png", destination("/"))
    }

    @Test fun namesTheFileWhenThePathIsNotAFolder() {
        assertEquals("/home/me/notes/b.png", destination("notes/b.png"))
        assertEquals("/home/me/notes/a.png", destination("~/notes/a.png"))
    }

    @Test fun needsTheFolderToBeThere() {
        assertEquals("/home/me/missing", assertThrows(NoFolder::class.java) { destination("missing/") }.path)
        assertEquals("/home/me/missing", assertThrows(NoFolder::class.java) { destination("missing/b.png") }.path)
    }

    @Test fun needsAPathEndingInASlashToBeAFolder() {
        assertThrows(NoFolder::class.java) { destination("notes/a.png/") }
    }

    @Test fun refusesToReplaceAFolder() {
        assertThrows(NotAFile::class.java) {
            runBlocking { Uploads.destination("~", "notes", home) { server[it] ?: ServerEntry.Missing } }
        }
    }
}

package com.bekti.bektty.session

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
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

    @Test fun quotesPathsThatAShellWouldSplit() {
        assertEquals("/tmp/a.png", Uploads.quote("/tmp/a.png"))
        assertEquals("'/home/my files/a.png'", Uploads.quote("/home/my files/a.png"))
        assertEquals("'/home/it'\\''s/a.png'", Uploads.quote("/home/it's/a.png"))
    }
}

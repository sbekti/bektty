package com.bekti.bektty.session

import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImagesTest {
    private val day = 24 * 60 * 60L

    @Test fun namesImagesByTime() {
        assertEquals(
            "2026-12-03-153012-482.png",
            Images.name(LocalDateTime.of(2026, 12, 3, 15, 30, 12, 482_000_000), "png")
        )
    }

    @Test fun deletesOnlyItsOwnImagesPastAWeek() {
        val now = 100 * day
        assertTrue(Images.expired("2026-12-03-153012-482.png", now - 8 * day, now))
        assertFalse(Images.expired("2026-12-03-153012-482.png", now - 6 * day, now))
        assertFalse(Images.expired("notes.txt", now - 30 * day, now))
        assertFalse(Images.expired("2026-12-03-153012-482.png", null, now))
    }

    @Test fun quotesPathsOnlyWhenNeeded() {
        assertEquals("/home/me/.cache/bektty/images/a.png", Images.quote("/home/me/.cache/bektty/images/a.png"))
        assertEquals("'/home/my files/a.png'", Images.quote("/home/my files/a.png"))
        assertEquals("'/home/it'\\''s/a.png'", Images.quote("/home/it's/a.png"))
    }
}

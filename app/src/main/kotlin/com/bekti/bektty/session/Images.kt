package com.bekti.bektty.session

import java.time.Duration
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** Pasted images go to ~/.cache/bektty/images on the server, and BekTTY deletes its own after a week. */
internal object Images {
    val DIRECTORY = listOf(".cache", "bektty", "images")
    val KEEP: Duration = Duration.ofDays(7)

    private val NAME_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss-SSS")
    private val NAME = Regex("\\d{4}-\\d{2}-\\d{2}-\\d{6}-\\d{3}\\.[a-z]+")
    private val PLAIN = Regex("[A-Za-z0-9_./+-]+")

    fun name(time: LocalDateTime, extension: String) = "${NAME_TIME.format(time)}.$extension"

    /** True for an image BekTTY uploaded, modified at [modified] epoch seconds, that is past keeping at [now]. */
    fun expired(name: String, modified: Long?, now: Long): Boolean =
        NAME.matches(name) && modified != null && now - modified > KEEP.seconds

    /** [path] as a shell word: plain, or in single quotes when it has other characters. */
    fun quote(path: String): String = if (PLAIN.matches(path)) path else "'" + path.replace("'", "'\\''") + "'"
}

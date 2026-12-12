package com.bekti.bektty.session

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Pasted files go to the host's upload folder on the server, /tmp unless set, named with the time they
 * were uploaded. BekTTY never deletes them: the system cleans /tmp, and other folders are the user's.
 */
internal object Uploads {
    private val NAME_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd-HHmmss-SSS")
    private val UNSAFE = Regex("[^A-Za-z0-9._-]+")
    private val PLAIN = Regex("[A-Za-z0-9_./+-]+")
    private const val MAX_NAME = 80

    /** The name to upload [fileName] as at [time]: the time first, so names sort and never collide. */
    fun name(time: LocalDateTime, fileName: String): String {
        val safe = fileName.replace(UNSAFE, "-").replace("-.", ".").trim('-', '.').takeLast(MAX_NAME)
        return NAME_TIME.format(time) + if (safe.isEmpty()) "" else "-$safe"
    }

    /**
     * The absolute path of [folder] on a server where [home] is the user's home folder. ~ means home,
     * and a relative path starts in [from].
     */
    fun resolve(folder: String, home: String, from: String = home): String {
        val path = when {
            folder == "~" -> home
            folder.startsWith("~/") -> home + folder.drop(1)
            folder.startsWith("/") -> folder
            else -> "${from.trimEnd('/')}/$folder"
        }
        return path.trimEnd('/').ifEmpty { "/" }
    }

    /** [path] as a shell word: plain, or in single quotes when it has other characters. */
    fun quote(path: String): String = if (PLAIN.matches(path)) path else "'" + path.replace("'", "'\\''") + "'"
}

package com.bekti.bektty.session

import java.io.IOException
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** What is at a path on the server. */
enum class ServerEntry { Missing, Folder, File, Other }

/** There's no folder at [path] to upload into. */
class NoFolder(val path: String) : IOException("No folder at $path")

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

    /**
     * The full path that a file named [fileName] uploads to for [typed], as scp decides: into an existing
     * folder under its own name, or else as the file [typed] names, in a folder that must exist. A path
     * ending in / must be a folder. [entry] says what is at a path on the server.
     */
    suspend fun destination(
        typed: String,
        fileName: String,
        home: String,
        entry: suspend (String) -> ServerEntry
    ): String {
        val path = resolve(typed.trim().ifEmpty { "~" }, home)
        val target = when {
            entry(path) == ServerEntry.Folder -> path.trimEnd('/') + "/" + fileName

            typed.trim().endsWith('/') -> throw NoFolder(path)

            else -> path.also {
                val folder = path.substringBeforeLast('/').ifEmpty { "/" }
                if (entry(folder) != ServerEntry.Folder) throw NoFolder(folder)
            }
        }
        if (entry(target).let { it == ServerEntry.Folder || it == ServerEntry.Other }) throw NotAFile(target)
        return target
    }

    /** A hidden file beside [path] to upload to before replacing it, named with a random [tag]. */
    fun temporary(path: String, tag: Int): String =
        path.substringBeforeLast('/') + "/." + path.substringAfterLast('/') + ".bektty-" + "%06x".format(tag)

    /** [path] as a shell word: plain, or in single quotes when it has other characters. */
    fun quote(path: String): String = if (PLAIN.matches(path)) path else "'" + path.replace("'", "'\\''") + "'"
}

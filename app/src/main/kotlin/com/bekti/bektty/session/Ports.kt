package com.bekti.bektty.session

/** A TCP port a program listens on, on the server. [program] is known for the user's own programs on Linux. */
data class ListeningPort(val port: Int, val address: String, val program: String?) {
    /** The address to reach the program at from the server: loopback when it listens everywhere. */
    val target: String get() = if (address in WILDCARDS) LOOPBACK else address
}

/**
 * Lists listening TCP ports with ss, or netstat where ss is missing, as on macOS.
 * Both print the local address as the fourth column.
 */
internal const val LISTENING_PORTS_COMMAND = "ss -Hltnp 2>/dev/null || netstat -an -p tcp"

/** Reads ss or netstat output into ports, lowest first, one entry each, without SSH's own port. */
internal fun parseListeningPorts(output: String): List<ListeningPort> = output.lineSequence()
    .map { it.trim().split(WHITESPACE) }
    // ss lines start with the state, and netstat lines end with it.
    .filter { it.size > LOCAL_COLUMN && (it.first() == LISTEN || it.last() == LISTEN) }
    .mapNotNull { fields ->
        val local = fields[LOCAL_COLUMN]
        // ss puts a colon before the port, netstat a dot.
        val separator = if (fields.first() == LISTEN) local.lastIndexOf(':') else local.lastIndexOf('.')
        val port = local.substring(separator + 1).toIntOrNull() ?: return@mapNotNull null
        val address = local.substring(0, separator.coerceAtLeast(0)).removeSurrounding("[", "]").substringBefore('%')
        ListeningPort(port, address, PROGRAM.find(fields.drop(LOCAL_COLUMN + 1).joinToString(" "))?.groupValues?.get(1))
    }
    .filter { it.port != SSH_PORT }
    .groupBy { it.port }
    .map { (_, same) -> same.firstOrNull { it.program != null } ?: same.first() }
    .sortedBy { it.port }

private const val LISTEN = "LISTEN"
private const val LOCAL_COLUMN = 3
private const val SSH_PORT = 22

/** The IPv4 loopback address. */
internal const val LOOPBACK = "127.0.0.1"
private val WHITESPACE = Regex("\\s+")
private val PROGRAM = Regex("users:\\(\\(\"([^\"]+)\"")
private val WILDCARDS = setOf("*", "0.0.0.0", "::", "")

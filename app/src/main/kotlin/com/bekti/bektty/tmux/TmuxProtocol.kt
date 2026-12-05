package com.bekti.bektty.tmux

import com.bekti.bektty.session.TmuxSession
import com.bekti.bektty.terminal.CellRect
import com.bekti.bektty.terminal.SplitTree
import java.io.ByteArrayOutputStream

/** Switches a PTY between ordinary terminal bytes and the framed tmux -CC stream. */
internal class ControlFraming(
    private val shell: (ByteArray) -> Unit,
    private val enter: () -> Unit,
    private val line: (ByteArray) -> Unit,
    private val leave: () -> Unit,
    /** True for a stream that is already in control mode, such as a resumed one. */
    inControlMode: Boolean = false
) {
    private val open = "\u001bP1000p".toByteArray()
    private val close = byteArrayOf(27, 92)
    private val exit = "%exit".toByteArray()
    private val buffer = ByteArrayOutputStream()
    private var matched = 0

    // True right after tmux's %exit line, the one place where ESC \ ends control mode. Anywhere else,
    // as in the hyperlinks of a pane that capture-pane -e returns, it is part of a line.
    private var exited = false

    /** True between the start of control mode and its end. */
    var active = inControlMode
        private set

    fun receive(bytes: ByteArray) {
        for (byte in bytes) {
            val marker = if (active) close else open
            if (watching() && byte == marker[matched]) {
                matched++
                if (matched == marker.size) {
                    if (active) {
                        buffer.reset()
                        exited = false
                        leave()
                    } else {
                        flushShell()
                        enter()
                    }
                    active = !active
                    matched = 0
                }
                continue
            }

            if (matched > 0) {
                buffer.write(marker, 0, matched)
                matched = 0
            }
            if (watching() && byte == marker[0]) {
                matched = 1
            } else if (active && byte == 10.toByte()) {
                val value = buffer.toByteArray()
                buffer.reset()
                val text = if (value.lastOrNull() == 13.toByte()) value.copyOf(value.size - 1) else value
                exited = isExit(text)
                line(text)
            } else {
                check(buffer.size() < MAX_LINE_BYTES) { "A tmux response exceeded the supported length." }
                buffer.write(byte.toInt())
            }
        }
        if (!active) flushShell()
    }

    private fun watching() = !active || (exited && buffer.size() == 0)

    /** True for `%exit`, with or without a reason after it. */
    private fun isExit(line: ByteArray) = line.size >= exit.size && exit.indices.all { line[it] == exit[it] } &&
        (line.size == exit.size || line[exit.size] == SPACE)

    private fun flushShell() {
        if (buffer.size() == 0) return
        shell(buffer.toByteArray())
        buffer.reset()
    }

    private companion object {
        const val MAX_LINE_BYTES = 2 * 1024 * 1024
        const val SPACE: Byte = 32
    }
}

/**
 * Decodes a line of `capture-pane -C`, which writes a backslash as `\\` and other control characters,
 * such as ESC, as `\ooo` in octal. Escaped this way, replies carry no raw ESC that a program between
 * tmux and BekTTY, such as Eternal Terminal's server, could take for the end of control mode.
 */
internal fun decodeCapture(line: String): String {
    if ('\\' !in line) return line
    val result = StringBuilder(line.length)
    var cursor = 0
    while (cursor < line.length) {
        val char = line[cursor]
        when {
            char != '\\' || cursor + 1 >= line.length -> result.append(char)

            line[cursor + 1] == '\\' -> {
                result.append('\\')
                cursor++
            }

            cursor + OCTAL_DIGITS < line.length && (1..OCTAL_DIGITS).all { line[cursor + it] in '0'..'7' } -> {
                result.append(line.substring(cursor + 1, cursor + 1 + OCTAL_DIGITS).toInt(OCTAL_RADIX).toChar())
                cursor += OCTAL_DIGITS
            }

            else -> result.append(char)
        }
        cursor++
    }
    return result.toString()
}

private const val OCTAL_DIGITS = 3
private const val OCTAL_RADIX = 8

internal fun decodeTmuxOutput(bytes: ByteArray, offset: Int): ByteArray {
    val result = ByteArrayOutputStream()
    var cursor = offset
    while (cursor < bytes.size) {
        if (bytes[cursor] == 92.toByte() && cursor + 3 < bytes.size &&
            (1..3).all { bytes[cursor + it].toInt() in 48..55 }
        ) {
            val decoded = ((bytes[cursor + 1].toInt() - 48) shl 6) or
                ((bytes[cursor + 2].toInt() - 48) shl 3) or (bytes[cursor + 3].toInt() - 48)
            result.write(decoded)
            cursor += 4
        } else {
            result.write(bytes[cursor++].toInt())
        }
    }
    return result.toByteArray()
}

internal fun parseTmuxLayout(value: String): SplitTree {
    var cursor = value.indexOf(',') + 1
    require(cursor == 5 && value.take(4).all { it.digitToIntOrNull(16) != null })
    val savedChecksum = value.take(4).toInt(16)
    val actualChecksum = value.substring(cursor).fold(0) { checksum, char ->
        (((checksum shr 1) or ((checksum and 1) shl 15)) + char.code) and 65535
    }
    require(savedChecksum == actualChecksum) { "Invalid tmux layout checksum" }

    fun number(): Int {
        val start = cursor
        while (value.getOrNull(cursor)?.isDigit() == true) cursor++
        return value.substring(start, cursor).toInt()
    }

    fun expect(char: Char) {
        require(value.getOrNull(cursor++) == char) { "Invalid tmux layout" }
    }

    fun read(depth: Int): SplitTree {
        require(depth < 64)
        val columns = number()
        expect('x')
        val rows = number()
        expect(',')
        val x = number()
        expect(',')
        val y = number()
        val rect = CellRect(columns, rows, x, y)
        return when (val token = value.getOrNull(cursor)) {
            '{', '[' -> {
                cursor++
                val children = mutableListOf(read(depth + 1))
                while (value.getOrNull(cursor) == ',') {
                    cursor++
                    children += read(depth + 1)
                }
                expect(if (token == '{') '}' else ']')
                SplitTree.Group(rect, token == '{', children)
            }

            else -> {
                expect(',')
                SplitTree.Leaf(rect, "%${number()}")
            }
        }
    }
    return read(0).also { require(cursor == value.length) }
}

internal fun quoteTmuxBuffer(text: String): String = buildString {
    append('"')
    text.replace("\r\n", "\n").replace('\r', '\n').forEach { char ->
        when (char) {
            '\n' -> append("\\n")
            '\t' -> append("\\t")
            '\\', '"', '$' -> append('\\').append(char)
            else -> if (!char.isISOControl()) append(char)
        }
    }
    append('"')
}

/** Parses `tmux list-sessions` output in the format name, windows, attached clients, separated by tabs. */
internal fun parseTmuxSessions(output: String): List<TmuxSession> = output.lines().mapNotNull { line ->
    val fields = line.split('\t')
    if (fields.size < SESSION_FIELDS || fields[0].isEmpty()) return@mapNotNull null
    TmuxSession(fields[0], fields[1].toIntOrNull() ?: 0, (fields[2].toIntOrNull() ?: 0) > 0)
}

private const val SESSION_FIELDS = 3

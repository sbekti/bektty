package com.bekti.bektty.session

import com.bekti.bektty.session.ConnectFailure.Reason
import java.io.ByteArrayOutputStream
import org.connectbot.sshlib.SessionExit
import org.connectbot.sshlib.SshClient

/** Runs [command] on the server. Returns its output, up to [limit] bytes, or null when it fails. */
internal suspend fun SshClient.exec(command: String, limit: Int = MAX_OUTPUT_BYTES): String? {
    val session = openSession() ?: throw ConnectFailure(Reason.Lost)
    return session.use {
        if (!it.requestExec(command)) return null
        val output = ByteArrayOutputStream()
        for (bytes in it.stdout) output.write(bytes, 0, bytes.size.coerceAtMost(limit - output.size()))
        val succeeded = (it.exitInfo.await() as? SessionExit.Status)?.code == 0L
        if (succeeded) output.toByteArray().decodeToString() else null
    }
}

private const val MAX_OUTPUT_BYTES = 65_536

package com.bekti.bektty.session

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Why a connection failed, in terms the UI can explain. [detail] carries server or library text, and
 * [cause] the error it came from, for the diagnostics log.
 */
class ConnectFailure(val reason: Reason, val detail: String? = null, cause: Throwable? = null) :
    Exception(detail ?: reason.name, cause) {
    enum class Reason {
        HostNotFound,
        Refused,
        Unreachable,
        HostKeyChanged,
        KeyMissing,
        SignInRejected,
        Canceled,
        EternalTerminal,
        Tmux,

        /** tmux on the host is older than BekTTY needs. The detail is its version. */
        TmuxTooOld,

        /** Rex isn't installed on the host, or its server refused BekTTY. The detail says what the server said. */
        Rex,
        Lost,
        JumpHostMissing,
        JumpHostLoop,

        /** The host is on the tailnet, and BekTTY's Tailscale node needs a sign-in or an admin's approval. */
        TailscaleSignIn,
        Other
    }

    companion object {
        /** Maps a network or library error to a failure. */
        fun from(error: Throwable): ConnectFailure = when (error) {
            is ConnectFailure -> error
            is UnknownHostException -> ConnectFailure(Reason.HostNotFound, cause = error)
            is ConnectException -> ConnectFailure(Reason.Refused, cause = error)
            is SocketTimeoutException, is NoRouteToHostException -> ConnectFailure(Reason.Unreachable, cause = error)
            else -> ConnectFailure(Reason.Other, error.message ?: error.javaClass.simpleName, error)
        }
    }
}

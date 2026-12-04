package com.bekti.bektty.session

import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** Why a connection failed, in terms the UI can explain. [detail] carries server or library text. */
class ConnectFailure(val reason: Reason, val detail: String? = null) : Exception(detail ?: reason.name) {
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
        Lost,
        JumpHostMissing,
        JumpHostLoop,
        Other
    }

    companion object {
        /** Maps a network or library error to a failure. */
        fun from(error: Throwable): ConnectFailure = when (error) {
            is ConnectFailure -> error
            is UnknownHostException -> ConnectFailure(Reason.HostNotFound)
            is ConnectException -> ConnectFailure(Reason.Refused)
            is SocketTimeoutException, is NoRouteToHostException -> ConnectFailure(Reason.Unreachable)
            else -> ConnectFailure(Reason.Other, error.message ?: error.javaClass.simpleName)
        }
    }
}

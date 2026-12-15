package com.bekti.bektty.session

import kotlinx.coroutines.CompletableDeferred

/**
 * A question the connection asks the user, answered through [reply]. [host] names the host it is
 * about, which is a jump host while connecting through one.
 */
sealed class Prompt<T> {
    abstract val host: String

    internal val answer = CompletableDeferred<T?>()

    /** Answers the prompt. Null means Cancel. */
    fun reply(value: T?) {
        answer.complete(value)
    }

    /** The first connection to a server: trust its key? */
    class TrustHost(override val host: String, val endpoint: String, val algorithm: String, val fingerprint: String) :
        Prompt<Unit>()

    /** A program on [host] wants to sign with the key named [key], through agent forwarding. */
    class UseKey(override val host: String, val key: String) : Prompt<Unit>()

    /** Which tmux or Rex session to attach to. The answer is a session's [RemoteSession.id], or empty for a new one. */
    class ChooseSession(override val host: String, val sessions: List<RemoteSession>) : Prompt<String>()

    /** The account password. [retry] is true after a wrong one. */
    class Password(override val host: String, val destination: String, val retry: Boolean) :
        Prompt<PasswordAnswer>()

    /** Keyboard-interactive questions, such as a one-time code. */
    class Questions(
        override val host: String,
        val title: String,
        val instruction: String,
        val questions: List<Question>
    ) : Prompt<List<String>>()
}

class PasswordAnswer(val password: String, val save: Boolean)

/** A server question. [echo] is false for secrets. */
class Question(val text: String, val echo: Boolean)

/**
 * A tmux or Rex session on the server: what identifies it, its name, and, when the server says, how many
 * windows it has and whether a client is attached.
 */
data class RemoteSession(val id: String, val name: String, val windows: Int? = null, val attached: Boolean = false)

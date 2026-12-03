package com.bekti.bektty.session

import kotlinx.coroutines.CompletableDeferred

/** A question the connection asks the user, answered through [reply]. */
sealed class Prompt<T> {
    internal val answer = CompletableDeferred<T?>()

    /** Answers the prompt. Null means Cancel. */
    fun reply(value: T?) {
        answer.complete(value)
    }

    /** The first connection to a server: trust its key? */
    class TrustHost(val endpoint: String, val algorithm: String, val fingerprint: String) : Prompt<Unit>()

    /** The account password. [retry] is true after a wrong one. */
    class Password(val destination: String, val retry: Boolean) : Prompt<PasswordAnswer>()

    /** Keyboard-interactive questions, such as a one-time code. */
    class Questions(val title: String, val instruction: String, val questions: List<Question>) : Prompt<List<String>>()
}

class PasswordAnswer(val password: String, val save: Boolean)

/** A server question. [echo] is false for secrets. */
class Question(val text: String, val echo: Boolean)

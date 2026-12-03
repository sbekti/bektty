package com.bekti.bektty.ui.keys

/** A short, familiar name for an SSH key algorithm, such as "ED25519" or "RSA". */
fun keyTypeLabel(algorithm: String): String = when {
    algorithm == "ssh-ed25519" -> "ED25519"
    algorithm == "ssh-rsa" -> "RSA"
    algorithm.startsWith("ecdsa-") -> "ECDSA"
    else -> algorithm.removePrefix("ssh-").uppercase()
}

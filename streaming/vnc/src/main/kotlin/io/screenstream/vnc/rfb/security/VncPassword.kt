package io.screenstream.vnc.rfb.security

import java.security.SecureRandom

internal object VncPassword {
    private const val MAX_LENGTH = 8
    private const val GENERATED_CHARACTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private val random = SecureRandom()

    fun generate(previous: String? = null): String {
        var generated: String
        do {
            generated = buildString(MAX_LENGTH) {
                repeat(MAX_LENGTH) {
                    append(GENERATED_CHARACTERS[random.nextInt(GENERATED_CHARACTERS.length)])
                }
            }
        } while (generated == previous)
        return generated
    }

    fun isValid(password: String): Boolean =
        password.length in 1..MAX_LENGTH && password.all { it in ' '..'~' }
}

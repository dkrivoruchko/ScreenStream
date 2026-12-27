package io.screenstream.mjpeg

import io.screenstream.capture.ScreenCaptureException
import io.screenstream.capture.ScreenCaptureShutdownException
import io.screenstream.shared.logging.Logger
import kotlinx.coroutines.CancellationException

// Engine waiters and coroutine boundaries may wrap the same failure independently.
internal fun Throwable?.sharesCauseWith(other: Throwable?): Boolean =
    generateSequence(this) { it.cause }.take(8).any { a ->
        generateSequence(other) { it.cause }.take(8).any { b -> a === b }
    }

/** Only fixed labels and operation metadata belong in the log. Keep the real stack without exception text or nested errors. */
internal fun Logger.reportMjpegFailure(tag: String, message: String, error: Throwable?, details: String = "") {
    if (error is CancellationException) return
    val cause = generateSequence(error) { it.cause }.take(8).firstOrNull {
        it !is ScreenCaptureShutdownException && !(it is ScreenCaptureException && it.cause != null)
    }
    if (cause is CancellationException) return
    val text = "$message: ${details}type=${cause?.javaClass?.name ?: "none"}"
    if (cause == null) {
        w(tag, text)
    } else {
        val sanitized = Exception(message).apply { stackTrace = cause.stackTrace }
        e(tag, text, sanitized)
    }
}

package io.screenstream.vnc.rfb.framebuffer

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import java.util.concurrent.atomic.AtomicReference

/** Waiters for the next frame change share one signal and read the latest frame from the source. */
internal class RfbFramebufferChangeSignal {
    private val changeSignal = AtomicReference<CompletableDeferred<Unit>?>()

    fun nextChange(): Deferred<Unit> = checkNotNull(changeSignal.updateAndGet { it ?: CompletableDeferred() })

    fun signalChange() {
        changeSignal.getAndSet(null)?.complete(Unit)
    }
}

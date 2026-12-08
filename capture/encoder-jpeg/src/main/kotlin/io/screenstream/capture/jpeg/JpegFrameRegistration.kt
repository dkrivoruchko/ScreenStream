package io.screenstream.capture.jpeg

/**
 * Handle for one JPEG frame consumer. Keep it to [unregister] the consumer and await callback completion
 * before releasing resources the callback uses.
 */
public class JpegFrameRegistration internal constructor(
    private val unregisterAction: suspend () -> Unit,
) {
    /**
     * Closes this registration to new offers and fences callbacks whose worker has yet to claim entry. The worker
     * claims entry under the same gate used to close the registration. If the worker claims first, the consumer
     * body may start after closure and this call waits for it to finish. Its frame stays borrowed until exit.
     *
     * Successful return confirms that entered callbacks have exited and no callback from this registration can
     * enter. The previous handoff can still occupy the delivery slot.
     *
     * Capture can continue without a consumer. You can register a replacement after this registration completes,
     * while registration admission is open. The same completion rules apply when you repeat this call or when
     * capture stops or fails. Capture and codec retirement proceed independently of this wait.
     *
     * Cancellation ends only the caller's wait. Delivery stays closed and you can await the same handle again.
     * The wait has no deadline. It can remain pending if an entered callback never returns or if its return
     * cannot be confirmed. Call from outside this registration's callback and let the callback return independently
     * of the wait.
     *
     * @throws IllegalStateException if invoked from this registration's entered callback.
     * @throws kotlinx.coroutines.CancellationException if the caller is cancelled.
     */
    public suspend fun unregister(): Unit = unregisterAction()
}

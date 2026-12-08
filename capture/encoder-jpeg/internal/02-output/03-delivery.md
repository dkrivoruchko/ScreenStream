# Delivery

[JPEG usage](../../docs/usage.md#handle-jpeg-frames) defines the caller contract.
[Production](../01-session/01-production.md) owns commit identity, cache compatibility, and statistics.
This page owns the registration and callback handoff for committed frames.

## Delivery responsibility and owned roots

JPEG permits one attached registration and at most one physical handoff per session. The handoff retains
its exact registration and immutable frame. A newer JPEG can replace the cache while a handoff still holds
an earlier frame. The app owns copied bytes and protocol delivery.

## Semantic offer and exact correlation

A fresh commit can offer its exact frame to the attached registration. A compatible cached-first offer uses
the current capture revision and JPEG settings as authority while retaining the frame's original bytes,
identity, and metadata. Each registration gets one first eligible cache check. An eligible empty cache
consumes that check with no drop. A compatible frame with a busy handoff consumes the check and counts one
busy drop. A check without a live `Active` revision or with an incompatible cache candidate stays pending.
A fresh commit also consumes the registration's cached-first opportunity. An absent consumer adds no drop.

JPEG reserves the exact handoff under the output gate and dispatches it on a shared JPEG worker. A cached
callback can start before registration returns. Acceptance supplies no entry or return proof. A reserved
callback may enter with its original frame after a later capture or JPEG settings change. Unregister and
terminal cutoff can fence that handoff before the worker claims entry.

A definite dispatch rejection clears the exact unentered handoff and offers session-wide `InternalFailure`
through the revision's reporting port. Engine arbitrates the failure independently of the image revision's
currentness. The rejection adds no delivery drop.

## Borrowed frame lifetime

The worker claims entry and records its thread under the output gate before invoking the consumer. The
callback receives one `EncodedJpegFrame`. Its properties and copy methods check the exact callback thread
and live borrow. The frame facade revokes access in a `finally` block. The app can keep immutable metadata it
read during the callback and bytes it copied. `copyTo` validates the full destination range before writing
and copies the existing segments in order.

A callback that never exits keeps its borrow and handoff. An escaping `Error` revokes the borrow and clears
the handoff's frame reference. The ordinary return proof and physical handoff release remain unresolved.

## Closure handoff and queue-less progress

If a queued worker finds the registration retired or cutoff applied, it drops the retained frame and clears
the exact slot without entering the callback. On callback return or a caught `Exception`, including
`CancellationException`, the worker revokes the borrow and records return proof before optional diagnostics.
A callback exception counts once if JPEG accepts it before statistics freeze. The registration remains usable
while it is open.

A retired registration can detach and its unregister wait can complete before the worker finishes reporting.
If an ordinary exception escapes diagnostic reporting, the worker offers `InternalFailure`. The reporting
cleanup releases the exact slot. Both fresh and cached-first offers observe that slot until it is released, so
an eligible offer while it is occupied drops rather than waiting behind it.

## Consumer replacement and unregister

`unregister()` closes the exact registration under the gate the worker uses to claim entry. If unregister
wins, its wait can complete before the inert task runs. If the worker claims entry first, the consumer body
may start after unregister begins and the wait requires its exact return. The borrow stays live until callback
exit. Unregister called from its own callback rejects before mutation. Cancellation affects only that caller's
wait, and another wait on the same registration can observe completion.

A replacement can register after the old registration detaches if admission is still open. The old physical
handoff can still occupy the slot. In that interval an eligible cached-first offer to the replacement counts
once as busy, and the replacement can receive a later fresh commit.

## Terminal cutoff and physical retirement

Engine closes ordinary admission before attempting plugin cutoff. JPEG applies the output fence, which prevents
unentered callbacks from claiming entry, discards the pending commit and its wake, clears the cache, and freezes
JPEG accounting. Outside the output gate it requests statistics publication and reports settlement for any
discarded transferred input. The plugin then requests codec retirement. See [Engine's cutoff and close contract](../../../engine/docs/encoder-plugin.md#cut-off-and-close-the-encoder-session)
and [JPEG codec retirement](01-encoding.md#failure-containment-and-retirement).

Cutoff retires the registration under the output gate. If no callback is entered, it detaches the
registration and clears its callback reference. A later `unregister()` can complete on that proof while a
fenced task still holds the handoff slot.

Engine's normal terminal claim follows the synchronous cutoff attempt. Logical stop can complete while a
callback is entered, a handoff worker has yet to release its slot, codec work is settling, or JPEG statistics
publication is pending. An entered callback retains its exact borrow and can supply return proof after Engine
stops. Its registration remains the authority for that wait. A later run has its own registration and can
overlap a callback from the earlier run. The app coordinates any resources shared by those callbacks.

## Implementation and verification

[JpegOutput](../../src/main/kotlin/io/screenstream/capture/jpeg/internal/output/JpegOutput.kt) owns reservation,
cutoff, and callback safety. [EncodedJpegFrame](../../src/main/kotlin/io/screenstream/capture/jpeg/EncodedJpegFrame.kt)
owns facade checks. The [delivery](../03-testing/02-verification-contracts.md#del-01) and
[unregister](../03-testing/02-verification-contracts.md#unr-01) verification contracts map these obligations to
the output and integration tests.

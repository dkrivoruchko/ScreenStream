# Capture input

[Internals](../README.md) · [Architecture](../../docs/architecture.md) · [Verification contracts](../03-testing/02-verification-contracts.md)

A fresh [VNC capture encoder](../../src/main/kotlin/io/screenstream/capture/vnc/VncCaptureEncoder.kt)
accepts one Engine attachment. It rejects every later attachment, including after the first run ends. Its
[input owner](../../src/main/kotlin/io/screenstream/capture/vnc/internal/capture/CaptureInputOwner.kt)
holds the exact layout, loans, latest frame and reader pins. The
[Engine plugin contract](../../../engine/docs/encoder-plugin.md) defines call and settlement boundaries.

## Layout preparation and loans

Engine supplies the tightly packed, top-down RGBA8888 layout for the definitive capture plan. The
input owner prepares two exact-size direct slots off the synchronous `prepare()` call. It acknowledges
the exact preparation with `prepared()` once a slot can be lent and any incompatible displaced layout
has settled. It can reuse slots of the same dimensions. An equal byte count alone is insufficient
because the width fixes the row stride.

| Outcome | Engine problem |
| --- | --- |
| A framebuffer dimension exceeds 65535 | `InvalidRequest` |
| Allocation exhausts available storage | `ResourceExhausted` |
| The worker rejects dispatch or allocation raises an ordinary exception | `InternalFailure` |

Engine borrows a slot for exclusive readback. The input owner excludes the latest frame, any
slot with a peer read pin, and any outstanding loan. If both slots are occupied, `tryBorrow()`
returns `Busy`. When a slot becomes lendable, the owner selects the current preparation's
`inputAvailable()` callback if a borrow for that preparation reported `Busy` for lack of a slot.
Engine can then reconsider its latest source opportunity.
Continuity loss that releases the latest frame also rechecks pending preparation and availability.
A compatible preparation can become ready while the other slot is still pinned.
[Engine layout preparation](../../../engine/docs/encoder-plugin.md#prepare-an-input-layout) ·
[Engine loan and handback](../../../engine/docs/encoder-plugin.md#lend-and-return-an-input-buffer)

## Handback and frame authority

An eligible filled loan makes its original backing the latest frame and returns `Settled`
synchronously. A discarded or ineligible handback releases the loan. Eligibility uses live revision
and run admission. Codecs read the submitted backing directly without a full-frame copy.

The state lock protects selection and pinning. A read must present the exact current `VncFrameInfo`
instance to its originating capture encoder under the active Engine revision and open admission.
Engine can supersede a revision before the next notification arrives. After pinning, the codec
reads outside the state lock and releases the pin on success or failure. Multiple peers can pin
the same immutable pixels. Once a newer frame becomes current, an old slot can be reused after
its final pin or loan settles.

A pause withdraws availability. A compatible rate-only resume can reoffer the original pixels
and metadata with a fresh instance. Image continuity loss invalidates the old pixels and advances the
frame generation even when the next layout has the same dimensions. A later rate-only pause cannot
reverse that invalidation. [Engine revisions and continuity](../../../engine/docs/encoder-plugin.md#observe-capture-revisions)

The worker publishes conflated frame notices outside the Engine hook's call stack and the state lock.
A collector or `.value` read can see an earlier instance after it has lost authority. A frame instance
retains only metadata.
[Caller frame contract](../../docs/usage.md#observe-frame-availability)

## Cutoff and retirement

Cutoff fences new preparation setup, loans and peer reads. Entered work settles with the resources
it already acquired. The input owner retains loan storage through the exact handback and pinned
storage through the final reader's exit. It drops retired slot references after settlement. The
runtime decides when the direct memory is reclaimed.

Engine normally requests close after cutoff returns, pending preparation settles and Engine loans
return. If Engine session construction fails after attachment, it can call close directly.
Close also fences admission. Engine's logical stop can return while late work still holds slots.
The peer encoding session owns a separate lifetime and can carry on with its existing compression
history when the host supplies a new capture encoder.
[Engine plugin retirement](../../../engine/docs/encoder-plugin.md#cut-off-and-close-the-encoder-session) ·
[Logical stop](../../../engine/docs/usage.md#stop-a-capture-run)

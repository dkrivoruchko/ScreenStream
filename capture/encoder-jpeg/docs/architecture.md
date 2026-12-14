# From RGBA to JPEG

The engine controls [when to read the screen](../../engine/docs/settings.md#set-frame-timing).
The encoder controls which pixels to compress and which JPEG is available to a
subscriber. Your app controls the lifetime of any copies.

The typical path from a fresh read to a subscriber’s copy assumes compression succeeds.

```mermaid
flowchart TB
    accTitle: From a screen image to an app-owned copy
    accDescr: The engine fills a borrowed buffer. The encoder can publish a complete JPEG to a one-image cache. A subscriber borrows the latest compatible JPEG and can copy it.
    Read["Engine reads RGBA"] --> Pending["Pending pixels"]
    Pending --> Encode["Compress at selected quality"]
    Encode --> Check{"Still compatible?"}
    Check -->|Yes| Cache["Latest JPEG"]
    Check -->|No| Drop["Discard result"]
    Cache --> Claim["Subscriber selects JPEG"]
    Claim --> Copy["App copies bytes and metadata"]
```

## Where frames can be skipped

1. **Before a read.** The engine borrows one buffer at a time, before acquiring
   the latest image. A frame waiting for the worker blocks the next borrow even
   with a free buffer. The source can advance while the engine waits for
   [backpressure](../../engine/docs/encoder-plugin.md#lend-a-buffer-or-signal-backpressure) to clear.
2. **Before publication.** Returning a filled buffer settles the loan immediately.
   The worker can encode while the engine fills another buffer. It selects quality
   when choosing work. A quality or capture change can disqualify a successful
   encode before it reaches the cache.
3. **Before delivery.** Each publication replaces the cache entry. During a slow
   callback the worker can publish several images. The next selection takes the
   latest compatible JPEG. The image already selected stays valid for that callback.

There is no additional JPEG pacing timer. The read grant rate, encoding rate and
callback rate can differ. With a quiet source and an empty cache, a subscriber
can wait indefinitely.

## When pixels can return

**Replay** lends a cached JPEG to a new subscriber without encoding. A frame rate
change alone can preserve the cache. A subscriber receives a given publication at
most once, even if the screen stays unchanged.

**Re-encoding** creates a new JPEG from retained pixels. A changed quality hint
can trigger this without another screen read. If a pause alone prevented publication
of a successful encode, the worker can retry once at the same quality after
compatible capture resumes. Fresh compatible input takes priority. Rapid quality
edits can coalesce.

Both paths retain the original `outputInfo` and `readGrantTimeNs`. A newer active
configuration can already show a different frame rate. Loss of image continuity,
such as a change to the crop, prevents reuse even if dimensions match. A JPEG
already selected for delivery can still reach the callback.

## How compression is selected

`FrameworkOnly` skips native loading. The framework copies fresh pixels into
an Android bitmap and can reuse it for re-encoding.

[`Auto`](../src/main/kotlin/io/screenstream/capture/jpeg/JpegEncoder.kt)
checks the optional native library on the first encode. Encoders share the cached
load result. After a successful load each run probes the platform compressor.
If either is unavailable, `Auto` uses the framework. On API 24–29 the library
can load, but the [compressor requires API 30 or later](https://developer.android.com/ndk/reference/group/bitmap#androidbitmap_compress).
Other load or probe failures can end capture.

After a recoverable native rejection and successful cleanup, `Auto` switches
to the framework for the rest of the run. It retries that frame once if capture
is active, the pixels remain usable and the quality has not changed since selection.
If a pause prevents this retry, resumption alone does not restart it. Output storage
or transfer failures and exceptions propagated through JNI cannot trigger this retry.

Partial output never reaches the subscriber. A failed encode can leave an older
compatible JPEG available while capture continues. A delivered frame does not
identify its backend. The same hint can produce different bytes across devices
or backends.

## Budget for storage

The engine [transforms pixels](../../engine/docs/architecture.md#from-projection-to-pixels)
before readback. For output width *w* and height *h*, the encoder prepares two
direct buffers of *4 × w × h* bytes each. Framework encoding also uses a full-size
bitmap and can need a scratch row. Native encoding temporarily holds a complete
compressed image in native memory before copying segments into managed storage.

The managed pool can retain peak block capacity for three JPEGs. One may be
under construction, one cached and one still borrowed. Each JPEG must fit in
`Int.MAX_VALUE` bytes. This estimate excludes engine resources, earlier buffers
awaiting reclamation and your [app-owned copies](usage.md#keep-a-frame). Bound
queues by available memory. Recovery from memory exhaustion is not guaranteed.

## Read the counters

Call `jpeg.snapshotStats()` for a consistent view of this encoder. Compare it
with the engine’s [capture statistics](../../engine/docs/settings.md#observe-capture)
as separate observations.

1. A successful encode increases `encodedFrameCount` even if obsolete by completion.
   Only a JPEG that enters the cache increases `publishedFrameCount`.
2. Invalidation before the first delivery selection adds one to `staleFrameCount`,
   even for an unpublished JPEG. A selected JPEG never counts as stale, even if
   the callback throws. Replacement or shutdown alone adds nothing.
3. A normal callback return increases `deliveredFrameCount`. Replays count again.
   Encoding and callback failures have separate counts.

`encodedFps` covers the last complete one-second window aligned to attachment.
It starts at null and can fall to zero while the screen stays still. The average
encoding duration covers successful encodes, including any successful framework
retry and the preceding native attempt. Check the
[`JpegStats` KDoc](../src/main/kotlin/io/screenstream/capture/jpeg/JpegStats.kt) for precise
timing and counter rules. Outstanding work can change later snapshots even after
[logical shutdown](usage.md#stop-and-check-shutdown).

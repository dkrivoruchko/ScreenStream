# From RGBA to JPEG

The engine controls [when to read the screen](../../engine/docs/settings.md#set-frame-timing).
The encoder caches the latest compatible JPEG. Your app owns any
[copies it makes](usage.md#keep-a-frame).

## From capture to delivery

Encoding continues without a subscriber. Each publication replaces the cached JPEG.

```mermaid
flowchart TD
    accTitle: From a screen image to an app-owned JPEG
    accDescr: The encoder checks compatibility before caching a JPEG and again before delivery. New subscribers can replay the cache.
    Read["Engine reads RGBA"] --> Pending["One pending frame"]
    Pending --> Encode["Encode JPEG"]
    Retained["Retained pixels"] -.->|Re-encode| Encode
    Encode -->|Success| Publish{"Still compatible?"}
    Publish -->|No| Drop["Discard result"]
    Publish -->|Yes| Cache["Latest JPEG"]
    Cache --> Select{"Eligible for delivery?"}
    New["New subscriber"] -.->|Replay| Select
    Select -->|Yes| Callback["Borrow JPEG in callback"]
    Callback --> Copy["App can copy the bytes"]
```

Publication and selection both require active capture, compatible pixels and
unchanged quality. During a pause, the encoder cannot select even a cached JPEG.
A previously selected JPEG can arrive during a pause or after a quality
change, cancellation or stop.

## When pixels can return

**Replay** lends the cached JPEG to a new subscriber without encoding.
Each subscription receives a given publication at most once.

**Re-encoding** uses retained pixels without a new read. Changing
[quality](usage.md#change-settings) clears the cache and can trigger re-encoding.
With 80 → 65 → 80, a JPEG still being encoded at the original 80 cannot enter
the cache, even if the worker skips 65.

If only a pause blocks publication, the worker can re-encode once at the
same quality when compatible capture resumes. Fresh compatible input takes priority.

Both paths preserve the original `outputInfo` and `readGrantTimeNs`. A repeated
timestamp does not prove replay. Changing only the frame rate can preserve
the cache with its original rate. Losing image continuity, even through a
crop change that preserves dimensions, invalidates the cache and pending pixels.
It also prevents re-encoding of retained pixels.

## How compression is selected

`FrameworkOnly` skips native loading and reuses a bitmap for re-encoding.
On the first encode, [`Auto`](../src/main/kotlin/io/screenstream/capture/jpeg/JpegEncoder.kt)
loads the optional native library or reuses a load result shared across runs.
After a successful load, each run probes the
[platform compressor](https://developer.android.com/ndk/reference/group/bitmap#androidbitmap_compress).

| What happened | Result |
| --- | --- |
| Library or compressor unavailable | `Auto` uses the framework. The library can load on API 24–29, but the compressor requires API 30 or later. |
| Other load or probe failure | No fallback. Capture can end. |
| Recoverable native rejection and successful cleanup | `Auto` switches to the framework for the rest of the run. Compressor allocation failure can qualify. |
| JPEG storage exhausted | The encode fails without disabling native compression. |

After a recoverable rejection, the framework retries once if capture is active,
the pixels remain usable and quality has not changed since selection. If a pause
blocks this retry, resuming alone does not restart it. Storage, transfer and
buffer ownership failures or exceptions propagated through JNI never trigger it.

Bitmap allocation failure can end capture. A failed encode can leave the
previous compatible JPEG available. Subscribers never receive partial output.
Bytes can vary across devices or backends at the same quality. Frames do
not identify the backend.

## Backpressure and memory

### Where frames can be skipped

| Stage | What can wait or be skipped |
| --- | --- |
| Before a read | The engine [borrows one buffer](../../engine/docs/encoder-plugin.md#lend-a-buffer-or-signal-backpressure) before acquiring the latest image. A pending frame blocks the next borrow even with a free buffer. The source can advance meanwhile. |
| Before publication | Submission returns the loan immediately. The worker picks quality when selecting pixels and can encode while the engine fills another buffer. |
| Before delivery | A slow callback holds its JPEG while encoding continues. The subscriber can miss publications. The next selection takes the latest compatible JPEG. |

JPEG adds no pacing timer. Read, encode and callback rates can differ.
With an empty cache and a static image, a subscriber can wait indefinitely.

### Budget for memory

<a name="budget-for-storage"></a>
Each RGBA buffer needs 4 × width × height bytes at the [output size](../../engine/docs/architecture.md#from-projection-to-pixels).
These estimates exclude engine resources. Work from a previous run can still
hold memory when the next run starts.

| Stage | What to budget for |
| --- | --- |
| Capture | Two direct buffers per run, about 15.8 MiB in total at 1920 × 1080. Old buffers may await reclamation after resizing. |
| Encoding | The framework copies pixels into a bitmap retained until resize or worker exit. Allow 7.9 MiB at 1920 × 1080 plus possible padding and a scratch row. |
| Encoding | Native compression holds a complete JPEG until it copies the segments into managed storage. |
| Delivery | The managed pool can retain peak capacity for three JPEGs per run. One may be in progress, one cached and one borrowed until the callback returns. Each must fit in `Int.MAX_VALUE` bytes. |
| Delivery | App copies remain in use until their readers finish. Bound queues by available memory. |

Recovery from memory exhaustion is not guaranteed.

## Read the counters

Successful encodes count even if discarded. Only caching counts as publication.
Each normal callback return counts as delivery, including replay.

`staleFrameCount` counts invalidations before first selection, even without
publication. During a pause, changed quality, lost continuity or an obsolete
revision can invalidate an encode even if the same pixels appear later.
Replacement or shutdown alone adds nothing. A selected JPEG never counts as
stale, even if the callback throws.

[Average encoding time](../src/main/kotlin/io/screenstream/capture/jpeg/JpegStats.kt)
includes the native attempt before a successful framework retry.
[Encoder metrics](monitoring.md#understand-encoder-metrics) can change after
[shutdown](usage.md#stop-capture). The engine reports
[capture counters](../../engine/docs/settings.md#monitor-capture) separately.

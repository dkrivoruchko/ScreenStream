# Settings

[Internals](README.md) · [Choosing settings](../README.md#choosing-settings) · [Architecture: Settings](../docs/architecture.md#settings) · [Coordination](02-coordination.md)

MJPEG settings are the user's lasting choices for image processing, connection, access, the web page and automation. [Choosing settings](../README.md#choosing-settings) describes how to adjust the stream. [Architecture](../docs/architecture.md#settings) says which owner applies each group and why some groups wait until capture cleanup.

This guide follows a value from an editor to the running stream: the saved model and its validation, save ordering, how the Controller turns saved values into the values it uses, PIN preparation, and how the store handles unreadable data.

## Components and lifetimes

| Component | Responsibility | Lifetime |
| --- | --- | --- |
| [`MjpegSettings`](../src/main/kotlin/io/screenstream/mjpeg/settings/MjpegSettings.kt) | Owns the store, the save transaction and the edit-policy rules | Process singleton |
| [Settings models](../src/main/kotlin/io/screenstream/mjpeg/settings/MjpegSettingsModels.kt) | Define the five groups, their defaults, local validation and saved encoding | Immutable values |
| Shared [`JsonPreferencesStore`](../../../shared/src/main/kotlin/io/screenstream/shared/settings/JsonPreferencesStore.kt) | Keeps the model as JSON in a Preferences DataStore and recovers from unreadable data | Owned by `MjpegSettings` |
| Settings editors (`ui/settings`) | Hold drafts and save changed fields | One settings screen with retained drafts |
| `MjpegStreamingModuleController` | Decides which saved values take effect and hands them to their owners | One module instance |
| HTTP delivery | Creates viewing credentials from the applied access settings | One module instance |

Two readers observe the store. The settings screen collects saved snapshots directly. An open editor can show a draft that differs from the latest snapshot. The Controller collects the same snapshots and decides which values take effect now. The values it keeps are its **effective settings**. Saved and effective values can differ for a while, because a save takes time to be observed and capture freezes some setup values. Apart from preparing the PIN when an instance opens, the Controller never writes settings.

```mermaid
flowchart LR
    Editors -->|field transform| Store["MjpegSettings"]
    Store -->|saved snapshots| Editors
    Store -->|saved snapshots| Controller
    Controller -->|effective values| Owners["Capture attempt,<br/>address plan, HTTP"]
```

## Saved model and defaults

One immutable snapshot, `MjpegSettings.Data`, holds five groups: `image`, `network`, `access`, `web` and `behavior`. A group is the unit an editor changes, and every save replaces the whole snapshot atomically.

All five groups are saved, including the six-digit PIN. Several kinds of state exist only at runtime.

- discovered addresses and listener state
- the edit policy and the Controller's effective settings
- HTTP's token and viewing cookie
- statistics
- editor drafts and PIN reveal state

Each group's companion object defines its defaults. Model constructors and the "Default" lines in editors use these same constants. Saved JSON omits values equal to their defaults (see [Storage, serialization and recovery](#storage-serialization-and-recovery)). Changing a default constant therefore also changes the effective value for users whose saved snapshot held the old default.

| Group | Initial values |
| --- | --- |
| Image | Full area in color, no crop, rotation or mirroring, 50% scale, JPEG quality 80, automatic frame rate and encoder |
| Automation | Stop after 60 seconds without a matching address, app logo while inactive, skipped-frame warning on, screen wake lock and automatic stop on sleep disabled |
| Connection | Private IPv4 addresses on Wi-Fi and Ethernet, port 8080 |
| Web page | Background `#101418`, stream name shown at the top, controls at the bottom, both as auto-hiding overlays |
| Access | Protection off, no PIN, New PIN on open, hide PIN on capture, limit attempts with a three-minute block |

The stream-name default comes from the device manufacturer and model, falling back to "Android device". The `web` group has no default inside `Data`. Normal writes include the title, so later launches keep the saved name. [Importing older preferences](#importing-older-preferences) leaves the name open until a normal write. An explicitly empty name stays empty.

Editors start with **seed values** when the selected mode has no saved value yet.

- 30 FPS for an FPS limit
- 1 second for an interval
- AspectFit for a target size
- half the screen's maximum window size, rounded up, for target dimensions

Seeds only fill a draft. Saved data changes only when the user closes the editor with a valid draft that differs from the value the editor opened with.

Some saved values are dormant. The crop insets stay saved while crop is off, and the unselected choice of scale or target size stays saved too, so the user can switch back without retyping. A capture attempt sends `CropInsetsPx.ZERO` when crop is off and sends only the selected output-size variant. The JPEG backend is read once, when the attempt is admitted, and passed to `JpegEncoder()`. Capture transforms and timing go to the Engine. The encoder applies JPEG quality independently of the Engine's capture revision. [Capture parameters](../../../capture/engine/docs/settings.md#change-settings-and-recover) · [JPEG quality](../../../capture/encoder-jpeg/docs/usage.md#change-settings-and-check-progress)

## Validation

Validation runs when constructing a model, editing a setting and applying capture parameters.

1. **Saved model.** Constructing a group rejects locally invalid values, from any source, including editors and decoding. Invalid inputs include the following.
   - a scale percentage that is nonfinite, or not above zero after division by 100 (so tiny positive values that underflow are rejected too)
   - JPEG quality outside 0–100
   - a target-size selection without a saved target
   - an empty filter group
   - an HTTP port outside 1024–65535
   - an address-loss delay outside 10–1800 seconds
   - a PIN block duration below one minute
   - a PIN that is not six ASCII digits
   - a background that is not `#RRGGBB`
2. **Engine values.** The Engine's value constructors also reject invalid crop insets, target dimensions and frame-rate values. Dormant values are constructed too, so they must stay valid even while unused.
3. **Capture geometry.** Whether a crop leaves visible content, or whether an output size can be produced, depends on the actual capture, so the Engine checks it only when it applies the values. The timing of the rejection determines whether the attempt can continue.
   - **Before the first `Active` assignment.** If the geometry rejection wins terminal selection, startup fails and the attempt ends with an error. Successful cleanup returns the open module to idle, where Start requires a ready listener.
   - **After the first `Active` assignment.** A recoverable geometry problem can suspend output while `start()` is still pending. The app offers Stop throughout suspension, including before startup is confirmed. Capture conditions or a changed capture request can let output resume. A persistent problem can suspend the same settings again. MJPEG sends only unequal capture parameters and schedules no retries. A quality-only edit leaves the capture paused.

   See [Image and geometry](../../../capture/engine/docs/settings.md#size-and-transform-the-image) and [Handle errors and recovery](../../../capture/engine/docs/settings.md#change-settings-and-recover).

The size editor's estimate is based on the device's maximum window size and is only guidance. Sharing a single app or rotating the device can produce a different result.

Some editors accept a narrower range than the stored model.

| Value | Saved model accepts | Native editor accepts |
| --- | --- | --- |
| Scale | Any finite percentage that stays above zero after division by 100 | 0.01%–200% |
| Target dimensions | Any positive size (Engine rule) | 1–8192 px |
| Stream name | Any string | One line, up to 64 UTF-16 code units |
| PIN block duration | One minute or more | 1–60 minutes |

The [stream name editor](../src/main/kotlin/io/screenstream/mjpeg/ui/settings/webpage/StreamName.kt) normalizes the initial draft and each edit. If the draft differs from the original name, dismissing the editor starts a save even without typing. Other edits leave the stored name alone.

The frame-rate editor offers Auto, a limit of 1–120 FPS or a sampling interval of 1–3600 seconds. The HTTP port editor and saved model accept ports 1024–65535. HTTP delivery itself accepts 1–65535.

## PIN generation and edits

The saved PIN is the six-digit code that viewers type. HTTP delivery creates its token and cookie separately and never saves them. See [HTTP delivery](07-http-delivery.md).

**Missing PIN.** Every save transaction ends with one rule: if protection is enabled and no PIN is saved, a PIN is generated in the same transaction. Generation uses `SecureRandom` and pads the result to six digits, so leading zeros are kept. Turning protection on can therefore never save an enabled state without a PIN. Turning protection off keeps the saved PIN.

Generation redraws if the result matches the current PIN. Earlier PINs remain eligible.

**New PIN on open.** When a module instance starts observing settings, it first runs one save transaction, before any snapshot reaches the Controller. If protection is on and the policy is New PIN on open, that transaction replaces the PIN. The Controller's first effective settings, and so the first HTTP access configuration, already contain the new PIN. The previous PIN is never applied in this instance.

With protection off, the opening transform leaves the settings unchanged. The save can still replace an invalid payload. Enabling protection later only fills a missing PIN. Start, Stop, leaving the screen and coming back never generate a new PIN. If the opening transaction fails, the settings observation fails and the module instance shuts down with a failure.

**Edits.** Both kinds of PIN edit are access changes, so they need the setup-edit policy described in the next section.

- **Generate new PIN** works with either PIN option.
- **A typed PIN** requires Permanent PIN. On dismissal the editor queues a save only for a manual draft of six ASCII digits that differs from the PIN the editor currently observes. The save transform checks the PIN option in the latest saved access group, so if a change of PIN option races with the edit, the PIN stays unchanged.

**Storage and display.** `SecretValue` hides the PIN in `toString()`, which keeps it out of generated strings and logs. Serialization still writes the digits as plain text into the app's private storage.

The PIN under Stream addresses comes from the Controller's effective settings, while the PIN editor shows the saved PIN. The two differ briefly after a save. They differ for longer while a setup edit waits for capture cleanup, as the next section explains.

Each place that shows the PIN keeps its own reveal state. Under Stream addresses, the PIN is masked again whenever the shown PIN changes or the hide-on-capture condition changes. That condition is true while a capture attempt is in progress and **Hide PIN when starting a stream** is on.

The Controller launches the attempt before publishing the screen update that asks the UI to mask the PIN. Neither consent nor capture waits for that repaint. [Access](../README.md#access) describes what users see.

## Edit policy and effective settings

The **edit policy** reflects the controller state last published to the screen.

- **All** means the module is open, the Controller has accepted settings, and it has either admitted no attempt or processed the latest attempt's successful cleanup. All applies even when no address is listening.
- **LiveOnly** applies during all other periods.
  - before the first settings are accepted
  - from attempt admission, which comes before consent, until the Controller processes successful cleanup
  - after cleanup fails
  - after shutdown begins

  Failed cleanup also ends the module instance through the terminal failure path. After the event loop exits, the screen keeps its last published state, including its edit policy. [Coordination](02-coordination.md#serialized-work-and-independent-shutdown)

Under LiveOnly, the Controller keeps some values from its previous effective settings when applying a new snapshot.

| Field | Under LiveOnly |
| --- | --- |
| JPEG backend | Previous effective value |
| HTTP port | Previous effective value |
| Access group, except Hide PIN when starting a stream | Previous effective values |
| Everything else, including Hide PIN when starting a stream | Newly observed value |

`EditPolicy.resolveUiEdit` uses the same mapping as `resolveForStream` to validate an edit. A proposed snapshot is allowed when this mapping leaves it unchanged. A live edit therefore succeeds even when the saved snapshot carries unchanged setup fields along with it.

The UI and controller enforce this policy independently.

1. **The save transaction.** Each settings group applies its transform inside the transaction. Groups with setup fields then call `resolveUiEdit` against the latest saved snapshot, using the policy the screen last received. A forbidden edit leaves the snapshot unchanged and shows no error, because the control should already have been disabled. This check only advises: the screen's policy can be one turn behind.
2. **The Controller.** It applies the LiveOnly mapping when it observes the save. This is the check that protects a running attempt.

The two checks can disagree. A setup edit admitted by the screen just before Start can be saved after the Controller has admitted the attempt. The attempt keeps its effective setup, and the saved value waits. When cleanup succeeds, the Controller applies the latest observed snapshot again, now under All. The waiting value then takes effect without another save.

A completed save never means the value is in use. [Effective settings and saves](02-coordination.md#effective-settings-and-saves) covers how each accepted group reaches its owner.

## Editors and save transactions

[Choosing settings](../README.md#choosing-settings) explains which controls to use for common changes.

- **Starting a draft.** Most editors start from the value observed when they open and keep their draft across later observations. The PIN editor is the exception: it follows the saved PIN until the user types, so a generated PIN appears straight away.
- **Saving a draft.** Closing an editor saves only a valid, changed draft. Most editors compare the draft with the value they opened with. The PIN editor compares it with the value it currently observes, as described under [PIN edits](#pin-generation-and-edits).
- **A save is a transform of the latest saved snapshot that touches only the edited fields.**
  - Crop insets are saved together as four values.
  - A target size saves width, height and content mode together.
  - Placement editors save only the properties the user changed.
  - A Network filter edit keeps whatever port is currently saved.
  - Switches, such as crop and PIN protection, flip the latest saved value.

`updateData` admits saves in the order they are called. Editors start saves undispatched, so each save reaches the store's fair mutex synchronously, before any dispatcher switch. The [Mutex contract](https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-core/kotlinx.coroutines.sync/-mutex/lock.html) resumes waiting callers in first-in, first-out order. Inside the mutex, the transform, missing-PIN generation, encoding and storage write run as one Preferences edit on the IO dispatcher.

The whole call runs in `NonCancellable`, including the wait for the mutex, so a save that has started continues after its screen leaves composition. The departed screen does not report the outcome. Failures from the transform or from storage propagate to the caller. Process death and storage failures keep their ordinary effects.

Save failures are logged. While the originating settings group is still composed, the UI shows a short Android Toast with that group's error message. Field validation stays inline, and cancellation does not show a failure message.

Editor drafts and editor visibility stay with each settings section as it moves between panes. They use Compose `retain` to also survive supported UI recreation such as configuration changes. The screen keeps the last saved snapshot so it can draw retained editors in its first frame, and removes the PIN from that copy. The PIN draft, its reveal state and the PIN editor's visibility use ordinary `remember`, so recreation discards them. Process death ends all retention, and only the saved values remain in DataStore.

## Importing older preferences

Before the first read or edit, [MjpegSettingsMigration](../src/main/kotlin/io/screenstream/mjpeg/settings/MjpegSettingsMigrations.kt) looks for `MJPEG_settings.preferences_pb`. An existing `DATA` key in the destination takes precedence even if its value needs repair. A corrupt source or an import that yields only defaults leaves the destination unchanged.

The old file had no stream name. Import keeps the required `web` object and omits `title` so a read can resolve the device default. A later normal write records the name.

Migration attempts to delete the source even on failure, before DataStore commits the result. If deletion succeeds and the commit fails, no source remains for another attempt. If deletion fails and the file remains, the error propagates or accompanies the original failure as a suppressed exception. A later initialization can then retry the migration.

## Storage, serialization and recovery

The store is the Preferences DataStore file `mjpeg.preferences_pb`, which holds one JSON string under the key `DATA`. The store file name is a fixed string, independent of the Gradle module name.

**Saved representations**

- **Crop insets:** four integers.
- **Target size:** width and height, plus the content mode when it is not AspectFit.
- **Network filter:** three sets.
- **Frame rate:** tagged as `Auto`, `MaxFps` with `fps`, or `SamplingInterval` with an ISO-8601 duration string.
- **PIN.** When present, `pin` is an object with the six digits stored as a string in `value`, for example `{"pin":{"value":"001234"}}`.
- **Background:** `#RRGGBB`.
- **Stream name.** Normal writes include the name even when it equals the default.

MJPEG relies on the shared `JsonPreferencesStore` for encoding, reading, saving and repair of the JSON payload.

1. **Encoding.** Unknown JSON keys are ignored on read, and properties equal to their declared defaults are omitted on write. A new field with a default can therefore be added without a migration. Because defaults are omitted, a saved snapshot does not pin values the user never changed (see [Saved model and defaults](#saved-model-and-defaults)).
2. **Reading.** A missing payload reads as the defaults. A payload counts as invalid if it is not a string, is malformed JSON, or decodes to a value a model constructor rejects. Each decoded model is cached against its raw JSON text, so an unchanged payload is not decoded again. The flow emits its first value only after the file has been read, and it does not repeat an equal value.
3. **Saving.** `updateData` runs the transform inside one Preferences edit. An invalid payload supplies the defaults as input and is replaced by the encoded result, even when that result equals the defaults. If the transform returns an equal value for a valid payload, the original JSON is kept. A missing payload stays absent if the transform returns the defaults. A save that returns normally is durable, and every collector then restarts its observation of the store.
4. **Repair.** A read or decode failure caused by I/O or serialization can trigger a repair: an edit that removes the payload if it still fails to decode. Reading then resumes, and a removed payload reads as the defaults, so the invalid JSON is gone.
   - **One repair until a successful read.** Only one repair is allowed before the next successful read. If the repair edit fails with I/O, or another failure arrives before that read, the flow emits the defaults and stops until a save returns normally or a new collection starts.
   - **Renewed after success.** After a successful read, a later failure in the same collection can be repaired again.
   - **No repair for corruption errors.** A `CorruptionException` that reaches the flow gets no repair and goes straight to the defaults.
   - **Unparseable Preferences file.** If DataStore cannot parse the Preferences file itself, it replaces the file with empty Preferences, which read as the defaults.
   - **Everything else.** Other failures and cancellation propagate.

Seeing defaults does not always mean storage holds defaults. An I/O failure can leave the stored value unknown. The next successful save uses the latest readable snapshot and replaces a payload that still fails to decode. A failure that propagates ends the Controller's settings observation and shuts the module instance down with a failure.

## Implementation and verification

The [models](../src/main/kotlin/io/screenstream/mjpeg/settings/MjpegSettingsModels.kt) own defaults, validation and encoding. [`MjpegSettings`](../src/main/kotlin/io/screenstream/mjpeg/settings/MjpegSettings.kt) owns the transaction and the edit-policy mapping. The shared [JSON store](../../../shared/src/main/kotlin/io/screenstream/shared/settings/JsonPreferencesStore.kt) owns repair behavior.

[Testing MJPEG](10-testing.md#control-clocks-and-callbacks) explains how to isolate the store and wait for a write.

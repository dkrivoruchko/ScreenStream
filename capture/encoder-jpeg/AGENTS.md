# ScreenStream JPEG Encoder module

- Keep JPEG Capture usable with the Capture Engine independently of the ScreenStream app and streaming modules.
- Design APIs for Kotlin first. Add simple, useful Java conveniences on a best-effort basis. Do not add compatibility promises solely for Java.
- Use the [internal index](internal/README.md) to find the owning docs and the [testing guide](internal/03-testing/01-testing.md) for verification.
- Keep Markdown, KDoc, source, and build files aligned. State key contracts and design decisions in the owning Markdown and leave code-level detail to KDoc and source. Investigate and report conflicts. Preserve every documented contract when simplifying. If the code has a defect, the documented rule stands. Update affected owning documentation and verification evidence with implementation changes.
- Get user agreement before changing what public or internal Markdown or KDoc states, unless the approved scope already authorizes the change.
- Review KDoc with the related Markdown and make targeted edits. Keep KDoc and comments self-contained and grounded in source. Kotlin symbol links are allowed. Keep repository Markdown links out of KDoc and comments.
- Use this module’s build configuration and the root settings it reads. Do not duplicate build version tables.

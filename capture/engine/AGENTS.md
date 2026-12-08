# ScreenStream Capture Engine module

- Keep the Engine usable as a standalone Android SDK independent of the ScreenStream app and streaming modules. Follow the [encoder plugin contract](docs/encoder-plugin.md) at the borrowed RGBA handoff.
- Design APIs for Kotlin first. Add simple, useful Java conveniences on a best-effort basis. Do not add compatibility promises solely for Java.
- Use the [internal index](internal/README.md) to find the owning docs. Follow its [documentation rules](internal/README.md#keep-documentation-aligned) and the [testing guide](internal/03-testing/01-testing.md).
- Get user agreement before changing what public or internal Markdown or KDoc states, unless the approved scope already authorizes the change.
- Review KDoc with the related Markdown and make targeted edits. Keep KDoc and comments self-contained and grounded in source. Kotlin symbol links are allowed. Keep repository Markdown links out of KDoc and comments.
- Use this module’s build configuration and the root settings it reads. Do not duplicate build version tables.

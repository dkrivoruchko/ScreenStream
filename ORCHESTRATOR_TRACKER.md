# VNC work tracker

## Draft accepted

No open draft blockers. Both flavors include view-only VNC, four Access profiles, automatic listeners, and negotiated DesktopSize. Connection and Image settings persist. Automation saves and applies three controls. AppLogo is the idle image. Corrupt settings reset to defaults. [Streaming guide](streaming/vnc/README.md) · [Encoder guide](capture/encoder-vnc/docs/usage.md)

Latest verification (2026-12-10): both debug builds and all 28 encoder tests passed. Encoder lint was clean. VNC lint reported three existing warnings and no errors. DataStore verification confirmed the obsolete idle-image setting is discarded on the next changed save and other settings survive.

## Open before release

1. Retest on devices and viewers. Cover all four Access profiles, LAN permission transitions, rotation and DesktopSize, Stop and reconnect, settings persistence, and the three Automation controls.
2. Check release packaging and update the F-Droid listings when VNC ships.

Prior checks covered TigerVNC, macOS Screen Sharing, AVNC, Mocha VNC Lite, and Android 17 LAN permission handling. Mocha worked with VncAuth and rejected X509Vnc.

## Deferred

Statistics, LAN discovery, alternate iOS TLS, public-CA certificates, reverse connections, and remote input.

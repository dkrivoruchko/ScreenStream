![ScreenStream banner](docs/images/hero.svg)
# ScreenStream

[![Google Play version and downloads](https://img.shields.io/badge/dynamic/regex?url=https%3A%2F%2Fplaybadges.pavi2410.com%2Fapp%2Fdetails%3Fid%3Dinfo.dvkr.screenstream&search=%22minInstalls%22%3A%5Cs*%28%5Cd%2B%29000000%5Cb.*%3F%22version%22%3A%5Cs*%22%28%5B%5E%22%5D%2B%29%22&replace=v%242%20%C2%B7%20%241M%2B%20downloads&label=Google%20Play&logo=googleplay&logoColor=white&style=flat-square&labelColor=24292F&color=1967D2)](https://play.google.com/store/apps/details?id=info.dvkr.screenstream)
[![F-Droid version](https://img.shields.io/f-droid/v/info.dvkr.screenstream?label=F-Droid&logo=fdroid&logoColor=white&style=flat-square&labelColor=24292F&color=22697B)](https://f-droid.org/packages/info.dvkr.screenstream/)
[![Latest GitHub release](https://img.shields.io/github/v/release/dkrivoruchko/ScreenStream?sort=date&logo=github&label=GitHub&style=flat-square&labelColor=24292F&color=51459A)](https://github.com/dkrivoruchko/ScreenStream/releases/latest)
![Android 7.0+](https://img.shields.io/badge/Android-7.0%2B-26734D?style=flat-square&labelColor=24292F&logo=android&logoColor=3DDC84)
[![License](https://img.shields.io/github/license/dkrivoruchko/ScreenStream?label=License&color=2867A3&style=flat-square&labelColor=24292F)](LICENSE)

ScreenStream is an open-source Android app for sharing your screen live. Viewers can watch in a browser, a video player or a VNC viewer.

The ad-free F-Droid build includes MJPEG, RTSP and VNC. The Google Play build also includes WebRTC and shows ads. Both require Android 7.0 or later.

<a href="https://play.google.com/store/apps/details?id=info.dvkr.screenstream"><img alt="Get it on Google Play" src="https://play.google.com/intl/en_us/badges/static/images/badges/en_badge_web_generic.png" height="100"/></a>
<a href="https://f-droid.org/packages/info.dvkr.screenstream/"><img src="https://f-droid.org/badge/get-it-on.png" alt="Get it on F-Droid" height="100"/></a>
<a href="https://screen-stream-over-http.en.softonic.com/android"><img src="docs/images/get-it-on-softonic.png" alt="Get it on Softonic" height="100"/></a>

## Stream modes

| Name in the app | How viewers watch | Internet | Audio | Encryption |
|---|---|---|---|---|
| [Direct browser sharing (MJPEG)](#mjpeg) | Web browser | Optional | No | No |
| [Worldwide browser sharing (WebRTC)](#webrtc) | Web browser | Required | Optional | Always encrypted |
| [Players and media servers (RTSP)](#rtsp) | Video player or media server | Optional | Optional | Optional (Client only) |
| [Sharing via a viewer app (VNC)](#vnc) | VNC viewer | Optional | No | Optional |

To share your screen, tap **Start stream** and approve screen sharing if Android asks.

MJPEG, VNC and RTSP **Server** mode work without internet when viewers can reach your device, for example on the same Wi-Fi. In RTSP **Client** mode, your device must be able to reach the media server.

> [!NOTE]
> Public or guest Wi-Fi can isolate devices on the same network, preventing direct connections.
> Some mobile carriers block incoming connections even when the device has a mobile IP address.

In WebRTC and RTSP, open **Audio settings** to include **Microphone**, **Internal audio** or both. Either option requires microphone permission. Internal audio requires Android 10 or later and works only when Android and the playing app allow capture.

ScreenStream uses Android's [MediaProjection](https://developer.android.com/reference/android/media/projection/MediaProjection) API to capture your screen.

Streaming can use a lot of mobile data, both for you and your viewers. Use Wi-Fi when you can. Delay and picture quality depend on your device, resolution and network.

## MJPEG

ScreenStream’s built-in HTTP server sends the screen to web browsers as a sequence of JPEG images. A link or QR code opens the web viewer, with no extra app or account.

**Documentation** · [MJPEG guide](streaming/mjpeg/README.md) · [Architecture](streaming/mjpeg/docs/architecture.md) · [Settings](streaming/mjpeg/docs/settings.md) · [Troubleshooting](streaming/mjpeg/README.md#troubleshooting)

- Multiple viewers can connect directly to the Android device at once.
- Image size, crop, rotation, mirroring and frame rate are adjustable while streaming.
- The frame rate adjusts automatically by default. A manual limit or lower JPEG quality can reduce traffic.
- An optional PIN limits who can watch.
- Direct links to the MJPEG stream and to single JPEG images work with compatible players and other apps.
- Connection settings let you choose IPv4, IPv6 or both and specify which address and network types to allow. Supported connections include Wi-Fi, Ethernet, mobile data, VPNs, device hotspots and USB tethering.
- Live statistics show viewer connections, frame rate and outgoing traffic.

The stream and PIN are **unencrypted**. Each viewer uses additional bandwidth.

## WebRTC

WebRTC mode streams the screen live over the internet to web browsers, including those on other networks. ScreenStream’s public signaling service helps the app connect to each viewer’s browser. WebRTC is available only in the [**Google Play version**](https://play.google.com/store/apps/details?id=info.dvkr.screenstream). The streaming device requires Google Play Store and up-to-date Google Play services.

**Browser viewing**

- Viewers watch at [screenstream.io](https://screenstream.io) in a desktop or mobile browser that supports WebRTC.
- Streams can include microphone audio, internal audio or both.
- Video and audio are always encrypted between the device and each viewer’s browser.

**Access control**

- Every stream has its own ID and is protected by a password.
- Shared links and QR codes include the ID and password. The web viewer fills in both fields automatically.
- The app lists connected viewers and can disconnect them individually.

Each viewer receives a separate stream and adds to the device’s upload traffic.

The web viewer and signaling server are open source in [ScreenStreamWeb](https://github.com/dkrivoruchko/ScreenStreamWeb).

## RTSP

RTSP mode streams the screen, with optional audio, to video players and media servers. Compatible players include [VLC media player](https://www.videolan.org/vlc/), [FFplay](https://ffmpeg.org/ffplay.html), [mpv](https://mpv.io/) and [gst-play-1.0](https://gstreamer.freedesktop.org/) (GStreamer).

| Feature | Server (default) | Client |
|---|---|---|
| Connection | Players connect directly to the device. | A media server such as [MediaMTX](https://github.com/bluenviron/mediamtx) distributes the stream. |
| Upload bandwidth | Increases with each viewer. | One stream for all viewers. |
| Access and security | No password or encryption support. | Supports authentication and optional encryption. |

To encrypt the stream to the media server, use an `rtsps://` address and set **RTSP protocol** to **TCP**.

- Video resolution, frame rate and bitrate are adjustable.
- Video uses H.264 or H.265, and audio uses Opus, AAC or G.711, depending on device and receiver support.
- Both modes support media transport over TCP or UDP.
- Server mode supports IPv4 and IPv6, network interface and address filters, and a configurable port.
- Optional ONVIF discovery lets compatible apps on the local network find active H.264 streams in Server mode.

## VNC

VNC mode streams the screen directly from the Android device to VNC viewer apps on computers, phones and tablets. Several viewers can watch at the same time. They can connect before a stream starts and stay connected between streams.

**Documentation** · [VNC guide](streaming/vnc/README.md) · [Architecture](streaming/vnc/docs/architecture.md) · [Settings](streaming/vnc/docs/settings.md) · [Troubleshooting](streaming/vnc/README.md#troubleshooting)

| Platform | [Tested viewers](streaming/vnc/README.md#choose-a-vnc-viewer) |
|---|---|
| Windows | TigerVNC, TightVNC Viewer |
| macOS | Screen Sharing, TigerVNC |
| Android | AVNC, bVNC |
| iOS | minimalVNC, Mocha VNC Lite |

Other compatible VNC viewers can also connect.

- The mode supports RFB 3.3 and 3.8 with Raw and ZRLE encoding.
- Sharing is view-only. No audio or remote control.
- Image size, crop, rotation, mirroring and frame rate are adjustable while streaming.
- Streams are always password-protected. By default, a new password is generated each time VNC mode opens. A permanent password is also supported.
- Optional encryption is available with viewers that support X509Plain (TLS).
- Live statistics show viewer connections, frame rate and outgoing traffic.

## Screenshots

<p>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/stream-mode-picker-dark.png">
    <img src="docs/images/stream-mode-picker-light.png" alt="Choose MJPEG, WebRTC, RTSP or VNC in the Google Play version" width="324">
  </picture>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/mjpeg-image-settings-dark.png">
    <img src="docs/images/mjpeg-image-settings-light.png" alt="MJPEG settings for cropping, image size, JPEG quality and frame rate" width="324">
  </picture>
</p>
<p>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/mjpeg-live-stats-dark.png">
    <img src="docs/images/mjpeg-live-stats-light.png" alt="MJPEG stream address and live statistics for one connected viewer" width="324">
  </picture>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/webrtc-audio-settings-dark.png">
    <img src="docs/images/webrtc-audio-settings-light.png" alt="WebRTC audio settings for the microphone and internal audio" width="324">
  </picture>
</p>
<p>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/rtsp-server-address-dark.png">
    <img src="docs/images/rtsp-server-address-light.png" alt="RTSP Server address and video encoder settings" width="324">
  </picture>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/vnc-viewer-access-dark.png">
    <img src="docs/images/vnc-viewer-access-light.png" alt="VNC viewer address and VncAuth access with the password hidden" width="324">
  </picture>
</p>
<p>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/streaming-notification-dark.png">
    <img src="docs/images/streaming-notification-light.png" alt="Android notification with a Stop button for the active stream" width="324">
  </picture>
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/app-about-dark.png">
    <img src="docs/images/app-about-light.png" alt="About ScreenStream with the app version and links to the source code and license" width="324">
  </picture>
</p>

## Developer

Developed by [Dmytro Kryvoruchko](https://www.linkedin.com/in/dkrivoruchko/). If you have any issues or ideas, feel free to contact me.

For supported Google Play releases, report vulnerabilities privately as described in the [security policy](SECURITY.md).

## Privacy and Terms

App [Privacy Policy](PrivacyPolicy.md) and [Terms & Conditions](TermsConditions.md)

## License

[MIT License](LICENSE)

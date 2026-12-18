# CrispDesk Android Host

Zero-root Android remote desktop host (`dev.crispdesk.host`) supporting:
- Hardware H.264 screen streaming (`MediaProjection` + `VirtualDisplay` + `MediaCodec` zero-copy Surface)
- Rootless touch, long-press, drag, mouse-wheel scroll, global navigation (Back / Home / Recents / Notifications / Lock Screen), and UTF-8 text injection via `AccessibilityService`
- Embedded HTTP + WebSocket binary server (`crisp-proto` compatible) with built-in WebCodecs hardware-accelerated viewer on port `7450`

## Quick Usage

1. Install `app-debug.apk` on your Android phone (Android 8.0+ / API 26+).
2. Open **CrispDesk Host** on your phone:
   - Tap **Enable Accessibility Service** → turn on **CrispDesk Remote Control**.
   - Tap **Start Screen Sharing** and accept the system capture prompt.
3. On your Windows / macOS / Linux computer (same Wi-Fi or Tailscale), open the URL shown on the phone (e.g., `http://192.168.3.x:7450/?token=123456`) in Chrome / Edge, or launch it in frameless app mode via `scripts/open-android-viewer.ps1`.

## Local Build

```powershell
$env:ANDROID_HOME = "D:\AndroidSdk"
$env:GRADLE_USER_HOME = "D:\GradleHome"
gradle -p platforms\android\host assembleDebug
```

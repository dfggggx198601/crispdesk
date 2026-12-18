# Platform Native Bridges (`platforms/`)

Platform-specific hardware capture, 4:4:4 encoding/decoding, GPU texture rendering, and global input hook implementations live here:

- `windows/`: DXGI Desktop Duplication / WGC + NVENC / Media Foundation (4:4:4) + D3D11 external texture + `WH_KEYBOARD_LL`
- `macos/`: ScreenCaptureKit + VideoToolbox (4:4:4) + Metal external texture + `CGVirtualDisplay` + Remote Unlock LaunchDaemon
- `linux/`: PipeWire Portal / Wayland + X11 fallback + VA-API / NVENC + Vulkan / EGL texture
- `android/`: Viewer (`MediaCodec` → `SurfaceTexture`) + Host (`MediaProjection` + `MediaCodec` + `AccessibilityService` rootless input)
- `ios/`: Viewer (`VideoToolbox` → `Metal`, hardware keyboard & touch gestures) + ReplayKit view-only extension

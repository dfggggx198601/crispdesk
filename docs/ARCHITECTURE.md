# CrispDesk Architecture Specification

## 1. Design Goals

1. **Crisp 4:4:4 Text Clarity**: Preserve full chroma resolution (`YUV 4:4:4` 8-bit/10-bit) for IDEs, terminals, and dense text on 1080p–4K monitors, falling back gracefully to `YUV 4:2:0` only when hardware requires it.
2. **Sub-Frame Latency**: Lock-free hot paths from capture → hardware encode → QUIC datagram pacing → hardware decode → zero-copy GPU texture presentation.
3. **True Native OS Integration**: Global keyboard capture (zero browser interception), native cross-OS shortcut remapping, virtual displays, and Android no-root remote control.
4. **Clean-Room & MIT Licensed**: 100% independently engineered in Rust, Flutter, and platform-native APIs.

---

## 2. Transport Layer (`crisp-transport`)

Instead of embedding multi-megabyte `libwebrtc`, CrispDesk uses **QUIC (RFC 9000 + RFC 9221 Unreliable Datagrams)** over direct LAN UDP, Tailscale/WireGuard mesh, or optional self-hosted UDP relay:

| Traffic Class | QUIC Channel | Reliability | Rationale |
| :--- | :--- | :--- | :--- |
| Video RTP-style chunks | QUIC Datagram | Unreliable + selective NACK/FEC | Zero head-of-line blocking; stale frames dropped immediately |
| Audio (Opus 48kHz stereo) | QUIC Datagram (high priority) | Unreliable | Bypasses video pacer to prevent audio glitches during bursts |
| Mouse hover (`10B` binary) | QUIC Datagram + settle resend | Unreliable | Smooth cursor on lossy Wi-Fi; final position guaranteed |
| Mouse clicks / Key events | Dedicated QUIC Stream #1 | Reliable ordered | Never drop a modifier key-up or button release |
| Control / Negotiation / Stats | Dedicated QUIC Stream #0 | Reliable ordered | Session handshake, codec/4:4:4 negotiation, display switching |
| Clipboard & File Transfer | Dedicated QUIC Stream #2+ | Reliable + BWE-paced | Automatically yields bandwidth to active video stream |

---

## 3. YUV 4:4:4 End-to-End Media Pipeline (`crisp-media`)

### 3.1 Chroma Negotiation Priority
During session handshake (`SessionOffer` / `SessionAnswer`), both peers exchange `CodecCapability` entries sorted by hardware preference:
1. `HEVC Main 4:4:4` (8-bit / 10-bit) — NVIDIA NVENC (Turing+), Apple Silicon VideoToolbox, Intel QSV (Gen12+), software/hybrid fallback
2. `AV1 4:4:4` — Next-gen GPU hardware support
3. `H.264 High 4:4:4 Predictive` — Broad fallback where HEVC 4:4:4 is unavailable
4. `HEVC Main 4:2:0` / `H.264 High 4:2:0` — Universal fallback (e.g., older Android SoCs)

### 3.2 Zero-Copy GPU Presentation
- **Windows**: `ID3D11Texture2D` (DXGI DDA / WGC) → GPU RGB-to-YUV444 compute shader → NVENC / MFT → Receiver DXVA/NVDEC → Flutter `D3D11` external texture.
- **macOS / iOS**: `CVPixelBuffer` (`kCVPixelFormatType_444YpCbCr8BiPlanarVideoRange` / `444YpCbCr10`) → `VideoToolbox` → `CVMetalTextureCache` → Flutter `Metal` external texture.
- **Linux**: `DMA-BUF` (PipeWire / Wayland / X11 SHM) → `VA-API` / `NVENC` → `Vulkan` / `EGL` external texture.
- **Android**:
  - **Viewer**: `MediaCodec` hardware decoder → `SurfaceTexture` → Flutter `Texture` widget.
  - **Host**: `MediaProjection` VirtualDisplay → `MediaCodec` hardware encoder + `AccessibilityService` (`dispatchGesture` / `performGlobalAction`) for rootless remote touch & navigation.

---

## 4. Cross-OS Input & Keymap Engine (`crisp-input`)

All key events travel as **hardware-independent USB HID / DOM physical key codes** plus modifier bitmasks. Remapping runs deterministically inside `crisp-input` before serialization:

- **Default `Windows -> macOS` Profile**:
  - `ControlLeft/Right ↔ MetaLeft/Right` (so `Ctrl+C/V/S/Z/W/T/Space` become `⌘+...`)
  - Optional **Single-Tap `Shift`** (≤ 350 ms, no chord) → native macOS `⌃+Space` IME toggle
  - Optional **`Shift+Delete`** → Finder `⌘+⌥+Backspace` permanent delete
- **Global Keyboard Hooks**:
  - Windows (`WH_KEYBOARD_LL`), macOS (`CGEventTap`), Linux (Wayland keyboard-shortcuts-inhibit / X11 GrabKeyboard) capture `Alt+Tab`, `Win+Space`, `Ctrl+W`, `Esc` cleanly when the remote viewport is focused.

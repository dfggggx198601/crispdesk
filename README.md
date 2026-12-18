# CrispDesk

**Ultra-low-latency, YUV 4:4:4 crisp-text native remote desktop across Windows, macOS, Linux, Android, and iOS.**

> Built clean-room in **Rust + Flutter + Native GPU/Hardware Codec pipelines** under the **MIT License**.

---

## Why CrispDesk?

Browser-based remote desktop tools are convenient, but they hit two hard physical walls:
1. **Chroma Subsampling Blur (YUV 4:2:0)**: Colored code and UI text on 1080p/1440p displays lose 75% of chroma resolution, looking noticeably softer than a local monitor.
2. **Browser Sandbox Interception**: OS and browser shortcuts (`Ctrl+W`, `Alt+Tab`, `Win+Space`, `Esc` on HTTP) get hijacked locally instead of reaching the remote machine.

**CrispDesk** keeps the extreme low-latency philosophy of modern P2P streaming while moving to a **100% native 5-platform architecture**:

- **True YUV 4:4:4 Sharp Text**: Hardware HEVC 4:4:4 / AV1 4:4:4 end-to-end pipeline with automatic graceful fallback to 4:2:0 when a peer GPU lacks 4:4:4 support.
- **QUIC Zero-HoL Transport**: TLS 1.3 encrypted QUIC transport — video frames, audio packets, and mouse movement travel over **QUIC Unreliable Datagrams (RFC 9221)** with zero head-of-line blocking; keyboard, clipboard, and file transfers travel over independent **QUIC Reliable Streams**.
- **First-Class Cross-OS Keymap Engine**: Native global keyboard hooks + built-in profile remapping (e.g., Windows → macOS `Ctrl ↔ ⌘`, single-tap `Shift` input-source switching, full `Alt+Tab` / `Ctrl+W` / `Esc` passthrough).
- **Multi-Platform Control & Host Support**:
  - **Viewer (Controller)**: Windows, macOS, Linux, Android, iOS
  - **Host (Controlled)**: Windows, macOS, Linux (Wayland / PipeWire / X11), and **Android** (no-root `MediaProjection` + `AccessibilityService`)
  - *(Note: iOS host supports screen viewing via `ReplayKit` only due to Apple OS sandbox restrictions prohibiting third-party global touch injection.)*

---

## Architecture Overview

```text
┌─────────────────────────────────────────────────────────────────────────┐
│                   Flutter 5-Platform UI Shell (app/)                    │
│        Windows · macOS · Linux · Android · iOS (Texture / HUD)          │
└───────────────────────────────┬─────────────────────────────────────────┘
                                │ FFI (crisp-ffi)
┌───────────────────────────────▼─────────────────────────────────────────┐
│                    Shared Rust Core Workspace (core/)                   │
│  ┌─────────────┐ ┌────────────────┐ ┌─────────────┐ ┌────────────────┐  │
│  │ crisp-proto │ │crisp-transport │ │ crisp-media │ │  crisp-input   │  │
│  │ Binary wire │ │ QUIC Datagrams │ │ 4:4:4 / HW  │ │ Cross-OS keymap│  │
│  │ & handshake │ │ Packetizer/BWE │ │ Negotiation │ │ & hook router  │  │
│  └─────────────┘ └────────────────┘ └─────────────┘ └────────────────┘  │
└───────────────────────────────┬─────────────────────────────────────────┘
                                │ Native Platform Bridges (platforms/)
┌───────────────────────────────▼─────────────────────────────────────────┐
│ Windows: DXGI/WGC + NVENC/MF (4:4:4) + D3D11 Texture + WH_KEYBOARD_LL  │
│ macOS:   ScreenCaptureKit + VideoToolbox (4:4:4) + Metal + CGVirtual   │
│ Linux:   PipeWire/Wayland/X11 + VA-API/NVENC + Vulkan/EGL              │
│ Android: MediaCodec + SurfaceTexture | Host: MediaProjection + A11y    │
│ iOS:     VideoToolbox + Metal + Hardware Keyboard / Touch Gestures     │
└─────────────────────────────────────────────────────────────────────────┘
```

See [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) and [docs/ROADMAP.md](docs/ROADMAP.md) for deep technical details and milestones.

---

## Repository Layout

```text
crispdesk/
├── core/
│   ├── crisp-proto/       # Wire protocol, 4:4:4 capability negotiation, binary input frames
│   ├── crisp-transport/   # Video frame packetizer/depacketizer, QUIC channel model, BWE
│   ├── crisp-media/       # Capture/Encoder/Decoder traits, YUV 4:4:4 vs 4:2:0 policy
│   ├── crisp-input/       # Cross-OS keymap engine (Win<->Mac Ctrl/Cmd, Shift-tap IME)
│   └── crisp-ffi/         # Stable C/Flutter FFI boundary
├── platforms/             # Platform-specific native capture, codec, render, and hook bridges
├── app/                   # Flutter 5-platform unified client & host UI
├── docs/                  # Architecture specification & milestone roadmap
└── .github/workflows/     # Continuous integration (Rust fmt, clippy, tests)
```

---

## Quick Start (Core Workspace)

Requires Rust 1.80+ (`cargo`):

```bash
cargo test --workspace
```

---

## License

Licensed under the [MIT License](LICENSE).

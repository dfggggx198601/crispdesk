# CrispDesk Roadmap

## M0 — Foundation & Protocol Core (Current)
- [x] Clean-room MIT repository structure & architecture specification
- [x] `crisp-proto`: Versioned handshake, 4:4:4 capability negotiation, compact binary input & video chunk wire codecs
- [x] `crisp-transport`: MTU-aware video frame packetizer/depacketizer, jitter/RTT tracker, congestion pacing interface
- [x] `crisp-media`: Cross-platform capture/codec/renderer traits & 4:4:4 negotiation selector
- [x] `crisp-input`: Deterministic cross-OS keymap engine (`Win <-> Mac` Ctrl/Cmd swap, single-tap Shift IME toggle)
- [x] `crisp-ffi`: C-ABI / Flutter FFI facade skeleton
- [x] GitHub Actions CI (`cargo fmt`, `cargo clippy`, `cargo test`)

## M1 — Desktop P2P MVP (Windows <-> macOS, YUV 4:4:4)
- [ ] QUIC server & client implementation (`quinn` + self-signed cert pinning / pre-shared token)
- [ ] Windows Host: DXGI Desktop Duplication + RGB→YUV444 compute shader + NVENC/MF HEVC 4:4:4 & 4:2:0
- [ ] macOS Host: ScreenCaptureKit + VideoToolbox HEVC 4:4:4 + native `CGVirtualDisplay` + Remote Unlock helper
- [ ] Windows & macOS Viewer: Flutter desktop UI + zero-copy D3D11/Metal external texture + native keyboard hook (`WH_KEYBOARD_LL` / `CGEventTap`)
- [ ] LAN discovery & Tailscale direct peer connection

## M2 — Audio, Clipboard, File Transfer & Linux Host
- [ ] Opus 48 kHz stereo audio over priority QUIC Datagrams (WASAPI loopback, CoreAudio, PipeWire)
- [ ] Bidirectional text/image/file clipboard sync & BWE-paced drag-and-drop file transfer
- [ ] Linux Host & Viewer: PipeWire Portal / Wayland + X11 fallback + VA-API/NVENC + Vulkan texture

## M3 — Android (Viewer + Host) & iOS (Viewer)
- [ ] Android Viewer: `MediaCodec` → `SurfaceTexture`, touch trackpad/direct modes, floating modifier dock
- [ ] Android Host: `MediaProjection` + `MediaCodec` + `AccessibilityService` rootless touch/navigation injection
- [ ] iOS Viewer: `VideoToolbox` → `Metal`, iPad Magic Keyboard & trackpad gestures, pinch-to-zoom

## M4 — Networking & Release Polish
- [ ] Optional self-hosted lightweight UDP relay / NAT hole-punching (STUN + ICE-lite)
- [ ] Hardware-verified benchmark suite (1080p/1440p/4K 4:4:4 latency & text PSNR/SSIM)
- [ ] Automated signed releases across all 5 platforms

//! Media capture, hardware codec negotiation (YUV 4:4:4 first), and GPU texture traits.

use crisp_proto::{ChromaSubsampling, CodecProfile, ColorDepth, VideoCodec};

/// Pixel memory layout used between capture, GPU shader conversion, and hardware codecs.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum PixelFormat {
    Bgra8,
    Yuv444Planar8,
    Yuv444BiPlanar8,
    Yuv444Planar10,
    Nv12,
    P010,
}

/// User preference for chroma fidelity vs bandwidth/compatibility.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ChromaPolicy {
    /// Strongly prefer YUV 4:4:4 (sharp colored text), fall back to 4:2:0 only if unsupported.
    Crisp444First,
    /// Require YUV 4:4:4 strictly; fail negotiation if either peer cannot do 4:4:4.
    Strict444,
    /// Prefer YUV 4:2:0 (lower bandwidth / widest mobile battery efficiency).
    Balanced420,
}

/// Negotiated encoding configuration agreed by host encoder and viewer decoder.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct NegotiatedVideo {
    pub codec: VideoCodec,
    pub chroma: ChromaSubsampling,
    pub depth: ColorDepth,
    pub width: u16,
    pub height: u16,
    pub fps: u16,
    pub both_hardware: bool,
}

fn codec_rank(codec: VideoCodec) -> u8 {
    match codec {
        VideoCodec::Hevc => 3,
        VideoCodec::Av1 => 2,
        VideoCodec::H264 => 1,
    }
}

fn chroma_rank(chroma: ChromaSubsampling, policy: ChromaPolicy) -> Option<u8> {
    match policy {
        ChromaPolicy::Crisp444First => Some(match chroma {
            ChromaSubsampling::Yuv444 => 3,
            ChromaSubsampling::Yuv422 => 2,
            ChromaSubsampling::Yuv420 => 1,
        }),
        ChromaPolicy::Strict444 => (chroma == ChromaSubsampling::Yuv444).then_some(3),
        ChromaPolicy::Balanced420 => Some(match chroma {
            ChromaSubsampling::Yuv420 => 3,
            ChromaSubsampling::Yuv422 => 2,
            ChromaSubsampling::Yuv444 => 1,
        }),
    }
}

/// Selects the optimal shared video profile between host encoders and viewer decoders.
pub fn negotiate_video_profile(
    host_encoders: &[CodecProfile],
    viewer_decoders: &[CodecProfile],
    desired_width: u16,
    desired_height: u16,
    desired_fps: u16,
    policy: ChromaPolicy,
) -> Option<NegotiatedVideo> {
    let mut best: Option<((u8, u8, u8, u8), NegotiatedVideo)> = None;

    for enc in host_encoders {
        for dec in viewer_decoders {
            if enc.codec != dec.codec || enc.chroma != dec.chroma || enc.depth != dec.depth {
                continue;
            }
            let Some(c_rank) = chroma_rank(enc.chroma, policy) else {
                continue;
            };
            let both_hw = enc.hardware && dec.hardware;
            let hw_rank = u8::from(both_hw);
            let depth_rank = u8::from(enc.depth == ColorDepth::Bit10);
            let score = (c_rank, hw_rank, codec_rank(enc.codec), depth_rank);

            let width = desired_width.min(enc.max_width).min(dec.max_width);
            let height = desired_height.min(enc.max_height).min(dec.max_height);
            let fps = desired_fps.min(enc.max_fps).min(dec.max_fps);
            if width < 2 || height < 2 || fps == 0 {
                continue;
            }

            let candidate = NegotiatedVideo {
                codec: enc.codec,
                chroma: enc.chroma,
                depth: enc.depth,
                width: width & !1,
                height: height & !1,
                fps,
                both_hardware: both_hw,
            };

            if best.is_none_or(|(best_score, _)| score > best_score) {
                best = Some((score, candidate));
            }
        }
    }

    best.map(|(_, cfg)| cfg)
}

/// Platform-agnostic frame descriptor passed across capture -> encode -> decode -> render.
#[derive(Debug, Clone)]
pub struct EncodedAccessUnit {
    pub timestamp_us: u64,
    pub keyframe: bool,
    pub codec: VideoCodec,
    pub chroma: ChromaSubsampling,
    pub bitstream: Vec<u8>,
}

/// Trait implemented by platform capture backends (DXGI/WGC, ScreenCaptureKit, PipeWire, MediaProjection).
pub trait FrameCapturer: Send {
    type Error;
    fn pixel_format(&self) -> PixelFormat;
    fn dimensions(&self) -> (u16, u16);
    fn request_keyframe(&mut self);
    fn stop(&mut self) -> Result<(), Self::Error>;
}

/// Trait implemented by platform hardware encoders (NVENC, VideoToolbox, VA-API, MediaCodec).
pub trait VideoEncoder: Send {
    type Error;
    fn set_bitrate(&mut self, bitrate_bps: u32) -> Result<(), Self::Error>;
    fn flush(&mut self) -> Result<(), Self::Error>;
}

/// Trait implemented by platform zero-copy GPU decoders (D3D11/NVDEC, VideoToolbox/Metal, MediaCodec/Surface).
pub trait VideoDecoder: Send {
    type Error;
    fn decode(&mut self, au: &EncodedAccessUnit) -> Result<(), Self::Error>;
}

#[cfg(test)]
mod tests {
    use super::*;

    fn prof(codec: VideoCodec, chroma: ChromaSubsampling, hardware: bool) -> CodecProfile {
        CodecProfile {
            codec,
            chroma,
            depth: ColorDepth::Bit8,
            hardware,
            max_width: 3840,
            max_height: 2160,
            max_fps: 120,
        }
    }

    #[test]
    fn prefers_hevc_444_when_both_peers_support_it() {
        let host = [
            prof(VideoCodec::H264, ChromaSubsampling::Yuv420, true),
            prof(VideoCodec::Hevc, ChromaSubsampling::Yuv420, true),
            prof(VideoCodec::Hevc, ChromaSubsampling::Yuv444, true),
        ];
        let viewer = [
            prof(VideoCodec::Hevc, ChromaSubsampling::Yuv420, true),
            prof(VideoCodec::Hevc, ChromaSubsampling::Yuv444, true),
        ];

        let chosen =
            negotiate_video_profile(&host, &viewer, 1920, 1080, 60, ChromaPolicy::Crisp444First)
                .unwrap();
        assert_eq!(chosen.codec, VideoCodec::Hevc);
        assert_eq!(chosen.chroma, ChromaSubsampling::Yuv444);
        assert!(chosen.both_hardware);
    }

    #[test]
    fn falls_back_gracefully_to_420_for_mobile_decoder() {
        let host = [
            prof(VideoCodec::Hevc, ChromaSubsampling::Yuv444, true),
            prof(VideoCodec::Hevc, ChromaSubsampling::Yuv420, true),
        ];
        let android_viewer = [prof(VideoCodec::Hevc, ChromaSubsampling::Yuv420, true)];

        let chosen = negotiate_video_profile(
            &host,
            &android_viewer,
            1920,
            1080,
            60,
            ChromaPolicy::Crisp444First,
        )
        .unwrap();
        assert_eq!(chosen.chroma, ChromaSubsampling::Yuv420);

        // Strict444 refuses 4:2:0 fallback.
        assert!(negotiate_video_profile(
            &host,
            &android_viewer,
            1920,
            1080,
            60,
            ChromaPolicy::Strict444,
        )
        .is_none());
    }
}

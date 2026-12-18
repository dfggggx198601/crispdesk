//! Wire protocol definitions for CrispDesk.
//!
//! All hot-path frames (mouse, keyboard, video chunk headers) use fixed-size,
//! little-endian binary layouts with zero heap allocation during encoding.

use std::fmt;

pub const PROTOCOL_VERSION: u16 = 1;

/// Wire tag identifiers for compact binary input messages.
pub const TAG_MOUSE_MOVE: u8 = 0x01;
pub const TAG_MOUSE_DOWN: u8 = 0x02;
pub const TAG_MOUSE_UP: u8 = 0x03;
pub const TAG_WHEEL: u8 = 0x04;
pub const TAG_KEY_DOWN: u8 = 0x05;
pub const TAG_KEY_UP: u8 = 0x06;
pub const TAG_TOUCH: u8 = 0x07;
pub const TAG_ANDROID_NAV: u8 = 0x08;
pub const TAG_TEXT_INPUT: u8 = 0x09;
pub const TAG_CONTROL: u8 = 0x0A;
pub const TAG_VIDEO_CHUNK: u8 = 0x10;

/// Supported video codecs.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum VideoCodec {
    H264 = 1,
    Hevc = 2,
    Av1 = 3,
}

impl VideoCodec {
    pub fn from_u8(v: u8) -> Option<Self> {
        match v {
            1 => Some(Self::H264),
            2 => Some(Self::Hevc),
            3 => Some(Self::Av1),
            _ => None,
        }
    }
}

/// Chroma subsampling mode — CrispDesk prioritizes `Yuv444` for sharp text.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
#[repr(u8)]
pub enum ChromaSubsampling {
    Yuv420 = 1,
    Yuv422 = 2,
    Yuv444 = 3,
}

impl ChromaSubsampling {
    pub fn from_u8(v: u8) -> Option<Self> {
        match v {
            1 => Some(Self::Yuv420),
            2 => Some(Self::Yuv422),
            3 => Some(Self::Yuv444),
            _ => None,
        }
    }
}

/// Color bit depth per channel.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
#[repr(u8)]
pub enum ColorDepth {
    Bit8 = 8,
    Bit10 = 10,
}

/// Advertised hardware/software codec profile for session capability negotiation.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct CodecProfile {
    pub codec: VideoCodec,
    pub chroma: ChromaSubsampling,
    pub depth: ColorDepth,
    pub hardware: bool,
    pub max_width: u16,
    pub max_height: u16,
    pub max_fps: u16,
}

/// Target operating system advertised in handshake for keymap auto-selection.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[repr(u8)]
pub enum PlatformKind {
    Windows = 1,
    MacOs = 2,
    Linux = 3,
    Android = 4,
    Ios = 5,
}

/// Protocol decoding error.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum ProtoError {
    Truncated { expected: usize, actual: usize },
    InvalidTag(u8),
    InvalidValue(&'static str),
}

impl fmt::Display for ProtoError {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Truncated { expected, actual } => {
                write!(
                    f,
                    "truncated frame: expected at least {expected} bytes, got {actual}"
                )
            }
            Self::InvalidTag(tag) => write!(f, "invalid wire tag: 0x{tag:02x}"),
            Self::InvalidValue(msg) => write!(f, "invalid field value: {msg}"),
        }
    }
}

impl std::error::Error for ProtoError {}

/// 10-byte unreliable mouse move frame (normalized 0..=65535 coordinates).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct MouseMoveFrame {
    pub modifiers: u8,
    pub x: u16,
    pub y: u16,
    pub seq: u32,
}

impl MouseMoveFrame {
    pub const SIZE: usize = 10;

    pub fn encode(&self) -> [u8; Self::SIZE] {
        let mut buf = [0u8; Self::SIZE];
        buf[0] = TAG_MOUSE_MOVE;
        buf[1] = self.modifiers;
        buf[2..4].copy_from_slice(&self.x.to_le_bytes());
        buf[4..6].copy_from_slice(&self.y.to_le_bytes());
        buf[6..10].copy_from_slice(&self.seq.to_le_bytes());
        buf
    }

    pub fn decode(bytes: &[u8]) -> Result<Self, ProtoError> {
        if bytes.len() < Self::SIZE {
            return Err(ProtoError::Truncated {
                expected: Self::SIZE,
                actual: bytes.len(),
            });
        }
        if bytes[0] != TAG_MOUSE_MOVE {
            return Err(ProtoError::InvalidTag(bytes[0]));
        }
        Ok(Self {
            modifiers: bytes[1],
            x: u16::from_le_bytes([bytes[2], bytes[3]]),
            y: u16::from_le_bytes([bytes[4], bytes[5]]),
            seq: u32::from_le_bytes([bytes[6], bytes[7], bytes[8], bytes[9]]),
        })
    }
}

/// 11-byte reliable mouse button frame.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct MouseButtonFrame {
    pub down: bool,
    pub modifiers: u8,
    pub button: u8,
    pub x: u16,
    pub y: u16,
    pub seq: u32,
}

impl MouseButtonFrame {
    pub const SIZE: usize = 11;

    pub fn encode(&self) -> [u8; Self::SIZE] {
        let mut buf = [0u8; Self::SIZE];
        buf[0] = if self.down {
            TAG_MOUSE_DOWN
        } else {
            TAG_MOUSE_UP
        };
        buf[1] = self.modifiers;
        buf[2] = self.button;
        buf[3..5].copy_from_slice(&self.x.to_le_bytes());
        buf[5..7].copy_from_slice(&self.y.to_le_bytes());
        buf[7..11].copy_from_slice(&self.seq.to_le_bytes());
        buf
    }

    pub fn decode(bytes: &[u8]) -> Result<Self, ProtoError> {
        if bytes.len() < Self::SIZE {
            return Err(ProtoError::Truncated {
                expected: Self::SIZE,
                actual: bytes.len(),
            });
        }
        let down = match bytes[0] {
            TAG_MOUSE_DOWN => true,
            TAG_MOUSE_UP => false,
            other => return Err(ProtoError::InvalidTag(other)),
        };
        Ok(Self {
            down,
            modifiers: bytes[1],
            button: bytes[2],
            x: u16::from_le_bytes([bytes[3], bytes[4]]),
            y: u16::from_le_bytes([bytes[5], bytes[6]]),
            seq: u32::from_le_bytes([bytes[7], bytes[8], bytes[9], bytes[10]]),
        })
    }
}

/// 6-byte reliable physical keyboard event frame (USB HID usage code).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct KeyEventFrame {
    pub down: bool,
    pub modifiers: u8,
    pub repeat: bool,
    pub hid_usage: u16,
}

impl KeyEventFrame {
    pub const SIZE: usize = 6;

    pub fn encode(&self) -> [u8; Self::SIZE] {
        let mut buf = [0u8; Self::SIZE];
        buf[0] = if self.down { TAG_KEY_DOWN } else { TAG_KEY_UP };
        buf[1] = self.modifiers;
        buf[2] = u8::from(self.repeat);
        buf[3] = 0;
        buf[4..6].copy_from_slice(&self.hid_usage.to_le_bytes());
        buf
    }

    pub fn decode(bytes: &[u8]) -> Result<Self, ProtoError> {
        if bytes.len() < Self::SIZE {
            return Err(ProtoError::Truncated {
                expected: Self::SIZE,
                actual: bytes.len(),
            });
        }
        let down = match bytes[0] {
            TAG_KEY_DOWN => true,
            TAG_KEY_UP => false,
            other => return Err(ProtoError::InvalidTag(other)),
        };
        Ok(Self {
            down,
            modifiers: bytes[1],
            repeat: bytes[2] != 0,
            hid_usage: u16::from_le_bytes([bytes[4], bytes[5]]),
        })
    }
}

/// Touch event action for mobile hosts (Android / iOS).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum TouchAction {
    Down = 0,
    Move = 1,
    Up = 2,
    Cancel = 3,
}

impl TouchAction {
    pub fn from_u8(v: u8) -> Option<Self> {
        match v {
            0 => Some(Self::Down),
            1 => Some(Self::Move),
            2 => Some(Self::Up),
            3 => Some(Self::Cancel),
            _ => None,
        }
    }
}

/// 11-byte touch event frame (normalized 0..=65535 screen coordinates).
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct TouchEventFrame {
    pub action: TouchAction,
    pub pointer_id: u8,
    pub x: u16,
    pub y: u16,
    pub seq: u32,
}

impl TouchEventFrame {
    pub const SIZE: usize = 11;

    pub fn encode(&self) -> [u8; Self::SIZE] {
        let mut buf = [0u8; Self::SIZE];
        buf[0] = TAG_TOUCH;
        buf[1] = self.action as u8;
        buf[2] = self.pointer_id;
        buf[3..5].copy_from_slice(&self.x.to_le_bytes());
        buf[5..7].copy_from_slice(&self.y.to_le_bytes());
        buf[7..11].copy_from_slice(&self.seq.to_le_bytes());
        buf
    }

    pub fn decode(bytes: &[u8]) -> Result<Self, ProtoError> {
        if bytes.len() < Self::SIZE {
            return Err(ProtoError::Truncated {
                expected: Self::SIZE,
                actual: bytes.len(),
            });
        }
        if bytes[0] != TAG_TOUCH {
            return Err(ProtoError::InvalidTag(bytes[0]));
        }
        let action = TouchAction::from_u8(bytes[1])
            .ok_or(ProtoError::InvalidValue("unknown touch action"))?;
        Ok(Self {
            action,
            pointer_id: bytes[2],
            x: u16::from_le_bytes([bytes[3], bytes[4]]),
            y: u16::from_le_bytes([bytes[5], bytes[6]]),
            seq: u32::from_le_bytes([bytes[7], bytes[8], bytes[9], bytes[10]]),
        })
    }
}

/// Global Android navigation and system action codes.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum AndroidNavAction {
    Back = 1,
    Home = 2,
    Recents = 3,
    Notifications = 4,
    QuickSettings = 5,
    PowerDialog = 6,
    LockScreen = 7,
    TakeScreenshot = 8,
    RequestKeyframe = 9,
}

impl AndroidNavAction {
    pub fn from_u8(v: u8) -> Option<Self> {
        match v {
            1 => Some(Self::Back),
            2 => Some(Self::Home),
            3 => Some(Self::Recents),
            4 => Some(Self::Notifications),
            5 => Some(Self::QuickSettings),
            6 => Some(Self::PowerDialog),
            7 => Some(Self::LockScreen),
            8 => Some(Self::TakeScreenshot),
            9 => Some(Self::RequestKeyframe),
            _ => None,
        }
    }
}

/// 2-byte Android global navigation/control command frame.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AndroidNavFrame {
    pub action: AndroidNavAction,
}

impl AndroidNavFrame {
    pub const SIZE: usize = 2;

    pub fn encode(&self) -> [u8; Self::SIZE] {
        [TAG_ANDROID_NAV, self.action as u8]
    }

    pub fn decode(bytes: &[u8]) -> Result<Self, ProtoError> {
        if bytes.len() < Self::SIZE {
            return Err(ProtoError::Truncated {
                expected: Self::SIZE,
                actual: bytes.len(),
            });
        }
        if bytes[0] != TAG_ANDROID_NAV {
            return Err(ProtoError::InvalidTag(bytes[0]));
        }
        let action = AndroidNavAction::from_u8(bytes[1])
            .ok_or(ProtoError::InvalidValue("unknown android nav action"))?;
        Ok(Self { action })
    }
}

/// Variable-length UTF-8 text injection frame (3-byte header + UTF-8 bytes, up to 64 KiB).
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct TextInputFrame {
    pub text: String,
}

impl TextInputFrame {
    pub fn encode(&self) -> Result<Vec<u8>, ProtoError> {
        let raw = self.text.as_bytes();
        let len = u16::try_from(raw.len())
            .map_err(|_| ProtoError::InvalidValue("text payload exceeds 65535 bytes"))?;
        let mut out = Vec::with_capacity(3 + raw.len());
        out.push(TAG_TEXT_INPUT);
        out.extend_from_slice(&len.to_le_bytes());
        out.extend_from_slice(raw);
        Ok(out)
    }

    pub fn decode(bytes: &[u8]) -> Result<Self, ProtoError> {
        if bytes.len() < 3 {
            return Err(ProtoError::Truncated {
                expected: 3,
                actual: bytes.len(),
            });
        }
        if bytes[0] != TAG_TEXT_INPUT {
            return Err(ProtoError::InvalidTag(bytes[0]));
        }
        let len = usize::from(u16::from_le_bytes([bytes[1], bytes[2]]));
        if bytes.len() < 3 + len {
            return Err(ProtoError::Truncated {
                expected: 3 + len,
                actual: bytes.len(),
            });
        }
        let text = std::str::from_utf8(&bytes[3..3 + len])
            .map_err(|_| ProtoError::InvalidValue("invalid utf-8 text payload"))?
            .to_owned();
        Ok(Self { text })
    }
}

/// Video chunk flags.
pub const VIDEO_FLAG_KEYFRAME: u8 = 0x01;
pub const VIDEO_FLAG_END_OF_FRAME: u8 = 0x02;

/// 20-byte header prefixed to every QUIC video datagram chunk.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct VideoChunkHeader {
    pub frame_id: u32,
    pub chunk_index: u16,
    pub chunk_count: u16,
    pub timestamp_us: u64,
    pub codec: VideoCodec,
    pub chroma: ChromaSubsampling,
    pub flags: u8,
}

impl VideoChunkHeader {
    pub const SIZE: usize = 20;

    pub fn is_keyframe(&self) -> bool {
        (self.flags & VIDEO_FLAG_KEYFRAME) != 0
    }

    pub fn encode(&self) -> [u8; Self::SIZE] {
        let mut buf = [0u8; Self::SIZE];
        buf[0] = TAG_VIDEO_CHUNK;
        buf[1] = self.codec as u8;
        buf[2] = self.chroma as u8;
        buf[3] = self.flags;
        buf[4..8].copy_from_slice(&self.frame_id.to_le_bytes());
        buf[8..10].copy_from_slice(&self.chunk_index.to_le_bytes());
        buf[10..12].copy_from_slice(&self.chunk_count.to_le_bytes());
        buf[12..20].copy_from_slice(&self.timestamp_us.to_le_bytes());
        buf
    }

    pub fn decode(bytes: &[u8]) -> Result<Self, ProtoError> {
        if bytes.len() < Self::SIZE {
            return Err(ProtoError::Truncated {
                expected: Self::SIZE,
                actual: bytes.len(),
            });
        }
        if bytes[0] != TAG_VIDEO_CHUNK {
            return Err(ProtoError::InvalidTag(bytes[0]));
        }
        let codec =
            VideoCodec::from_u8(bytes[1]).ok_or(ProtoError::InvalidValue("unknown video codec"))?;
        let chroma = ChromaSubsampling::from_u8(bytes[2])
            .ok_or(ProtoError::InvalidValue("unknown chroma subsampling"))?;
        let chunk_index = u16::from_le_bytes([bytes[8], bytes[9]]);
        let chunk_count = u16::from_le_bytes([bytes[10], bytes[11]]);
        if chunk_count == 0 || chunk_index >= chunk_count {
            return Err(ProtoError::InvalidValue("invalid chunk index/count"));
        }
        Ok(Self {
            codec,
            chroma,
            flags: bytes[3],
            frame_id: u32::from_le_bytes([bytes[4], bytes[5], bytes[6], bytes[7]]),
            chunk_index,
            chunk_count,
            timestamp_us: u64::from_le_bytes([
                bytes[12], bytes[13], bytes[14], bytes[15], bytes[16], bytes[17], bytes[18],
                bytes[19],
            ]),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn mouse_move_roundtrip() {
        let frame = MouseMoveFrame {
            modifiers: 0x0A,
            x: 32768,
            y: 65535,
            seq: 42_000,
        };
        let encoded = frame.encode();
        assert_eq!(encoded.len(), MouseMoveFrame::SIZE);
        assert_eq!(MouseMoveFrame::decode(&encoded).unwrap(), frame);
    }

    #[test]
    fn mouse_button_roundtrip() {
        let frame = MouseButtonFrame {
            down: true,
            modifiers: 0x01,
            button: 2,
            x: 1024,
            y: 2048,
            seq: 99,
        };
        let encoded = frame.encode();
        assert_eq!(MouseButtonFrame::decode(&encoded).unwrap(), frame);
    }

    #[test]
    fn key_event_roundtrip() {
        let frame = KeyEventFrame {
            down: true,
            modifiers: 0x08,
            repeat: false,
            hid_usage: 0x0006, // KeyC
        };
        let encoded = frame.encode();
        assert_eq!(KeyEventFrame::decode(&encoded).unwrap(), frame);
    }

    #[test]
    fn video_chunk_header_roundtrip() {
        let hdr = VideoChunkHeader {
            frame_id: 777,
            chunk_index: 3,
            chunk_count: 12,
            timestamp_us: 1_234_567_890,
            codec: VideoCodec::Hevc,
            chroma: ChromaSubsampling::Yuv444,
            flags: VIDEO_FLAG_KEYFRAME,
        };
        let encoded = hdr.encode();
        let decoded = VideoChunkHeader::decode(&encoded).unwrap();
        assert_eq!(decoded, hdr);
        assert!(decoded.is_keyframe());
    }

    #[test]
    fn touch_nav_and_text_frames_roundtrip() {
        let touch = TouchEventFrame {
            action: TouchAction::Move,
            pointer_id: 0,
            x: 12345,
            y: 54321,
            seq: 88,
        };
        assert_eq!(TouchEventFrame::decode(&touch.encode()).unwrap(), touch);

        let nav = AndroidNavFrame {
            action: AndroidNavAction::Back,
        };
        assert_eq!(AndroidNavFrame::decode(&nav.encode()).unwrap(), nav);

        let txt = TextInputFrame {
            text: "你好 CrispDesk!".to_owned(),
        };
        let enc = txt.encode().unwrap();
        assert_eq!(TextInputFrame::decode(&enc).unwrap(), txt);
    }

    #[test]
    fn video_chunk_rejects_invalid_bounds() {
        let mut encoded = VideoChunkHeader {
            frame_id: 1,
            chunk_index: 0,
            chunk_count: 1,
            timestamp_us: 0,
            codec: VideoCodec::Hevc,
            chroma: ChromaSubsampling::Yuv444,
            flags: 0,
        }
        .encode();
        // Set chunk_index = 2 >= chunk_count = 1
        encoded[8..10].copy_from_slice(&2u16.to_le_bytes());
        assert!(VideoChunkHeader::decode(&encoded).is_err());
    }
}

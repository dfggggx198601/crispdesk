//! QUIC datagram packetization, reassembly, and low-latency bandwidth estimation.

use crisp_proto::{
    ChromaSubsampling, ProtoError, VideoChunkHeader, VideoCodec, VIDEO_FLAG_END_OF_FRAME,
    VIDEO_FLAG_KEYFRAME,
};
use std::collections::BTreeMap;

/// Default conservative QUIC datagram MTU payload budget (fits IPv4/IPv6 + WireGuard/Tailscale).
pub const DEFAULT_DATAGRAM_MTU: usize = 1200;

/// Splits an encoded video access unit into MTU-sized QUIC datagram payloads.
#[derive(Debug, Clone)]
pub struct FramePacketizer {
    max_datagram_bytes: usize,
    next_frame_id: u32,
}

impl FramePacketizer {
    pub fn new(max_datagram_bytes: usize) -> Self {
        let safe_mtu = max_datagram_bytes.max(VideoChunkHeader::SIZE + 64);
        Self {
            max_datagram_bytes: safe_mtu,
            next_frame_id: 1,
        }
    }

    pub fn packetize(
        &mut self,
        codec: VideoCodec,
        chroma: ChromaSubsampling,
        timestamp_us: u64,
        keyframe: bool,
        payload: &[u8],
    ) -> Vec<Vec<u8>> {
        let max_payload = self.max_datagram_bytes - VideoChunkHeader::SIZE;
        let frame_id = self.next_frame_id;
        self.next_frame_id = self.next_frame_id.wrapping_add(1).max(1);

        if payload.is_empty() {
            return Vec::new();
        }

        let chunks: Vec<&[u8]> = payload.chunks(max_payload).collect();
        let total = u16::try_from(chunks.len()).expect("frame exceeds 65535 chunks");

        chunks
            .into_iter()
            .enumerate()
            .map(|(idx, slice)| {
                let mut flags = 0u8;
                if keyframe {
                    flags |= VIDEO_FLAG_KEYFRAME;
                }
                if idx + 1 == usize::from(total) {
                    flags |= VIDEO_FLAG_END_OF_FRAME;
                }
                let hdr = VideoChunkHeader {
                    frame_id,
                    chunk_index: idx as u16,
                    chunk_count: total,
                    timestamp_us,
                    codec,
                    chroma,
                    flags,
                };
                let mut datagram = Vec::with_capacity(VideoChunkHeader::SIZE + slice.len());
                datagram.extend_from_slice(&hdr.encode());
                datagram.extend_from_slice(slice);
                datagram
            })
            .collect()
    }
}

/// Completed video access unit reassembled from QUIC datagrams.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AssembledFrame {
    pub frame_id: u32,
    pub timestamp_us: u64,
    pub codec: VideoCodec,
    pub chroma: ChromaSubsampling,
    pub keyframe: bool,
    pub data: Vec<u8>,
}

struct PartialFrame {
    timestamp_us: u64,
    codec: VideoCodec,
    chroma: ChromaSubsampling,
    keyframe: bool,
    total_chunks: usize,
    received_chunks: usize,
    slots: Vec<Option<Vec<u8>>>,
}

/// Out-of-order resilient frame reassembler with stale-frame eviction to prevent HoL stalls.
pub struct FrameDepacketizer {
    max_in_flight: usize,
    last_emitted_id: Option<u32>,
    in_flight: BTreeMap<u32, PartialFrame>,
}

impl FrameDepacketizer {
    pub fn new(max_in_flight: usize) -> Self {
        Self {
            max_in_flight: max_in_flight.max(2),
            last_emitted_id: None,
            in_flight: BTreeMap::new(),
        }
    }

    pub fn push_datagram(&mut self, datagram: &[u8]) -> Result<Option<AssembledFrame>, ProtoError> {
        let hdr = VideoChunkHeader::decode(datagram)?;
        let body = &datagram[VideoChunkHeader::SIZE..];

        if let Some(last) = self.last_emitted_id {
            if hdr.frame_id <= last {
                // Drop late chunks belonging to already-emitted or expired frames.
                return Ok(None);
            }
        }

        let total = usize::from(hdr.chunk_count);
        let idx = usize::from(hdr.chunk_index);

        let entry = self
            .in_flight
            .entry(hdr.frame_id)
            .or_insert_with(|| PartialFrame {
                timestamp_us: hdr.timestamp_us,
                codec: hdr.codec,
                chroma: hdr.chroma,
                keyframe: hdr.is_keyframe(),
                total_chunks: total,
                received_chunks: 0,
                slots: vec![None; total],
            });

        if entry.total_chunks != total {
            return Err(ProtoError::InvalidValue("mismatched chunk_count in frame"));
        }

        if entry.slots[idx].is_none() {
            entry.slots[idx] = Some(body.to_vec());
            entry.received_chunks += 1;
        }

        let complete = entry.received_chunks == entry.total_chunks;
        if complete {
            let finished = self.in_flight.remove(&hdr.frame_id).unwrap();
            self.last_emitted_id = Some(hdr.frame_id);
            // Evict any older incomplete frames to avoid displaying stale video.
            self.in_flight.retain(|&id, _| id > hdr.frame_id);

            let total_len: usize = finished
                .slots
                .iter()
                .map(|s| s.as_ref().map_or(0, Vec::len))
                .sum();
            let mut data = Vec::with_capacity(total_len);
            for part in finished.slots.into_iter().flatten() {
                data.extend_from_slice(&part);
            }
            return Ok(Some(AssembledFrame {
                frame_id: hdr.frame_id,
                timestamp_us: finished.timestamp_us,
                codec: finished.codec,
                chroma: finished.chroma,
                keyframe: finished.keyframe,
                data,
            }));
        }

        while self.in_flight.len() > self.max_in_flight {
            if let Some((&oldest_id, _)) = self.in_flight.first_key_value() {
                self.in_flight.remove(&oldest_id);
            }
        }

        Ok(None)
    }
}

/// Lightweight desktop-tuned bandwidth estimator (LAN fast-start + loss/delay backoff).
#[derive(Debug, Clone)]
pub struct BandwidthEstimator {
    min_bps: u32,
    max_bps: u32,
    target_bps: u32,
    smoothed_rtt_ms: Option<f64>,
}

impl BandwidthEstimator {
    pub fn new(min_bps: u32, max_bps: u32) -> Self {
        let min_bps = min_bps.max(500_000);
        let max_bps = max_bps.max(min_bps);
        let start = 8_000_000u32.clamp(min_bps, max_bps);
        Self {
            min_bps,
            max_bps,
            target_bps: start,
            smoothed_rtt_ms: None,
        }
    }

    pub fn target_bps(&self) -> u32 {
        self.target_bps
    }

    /// LAN fast-start: jump immediately to crisp 4:4:4 bitrate when initial RTT < 15 ms.
    pub fn on_rtt_sample(&mut self, rtt_ms: f64) {
        if !rtt_ms.is_finite() || rtt_ms <= 0.0 {
            return;
        }
        let first = self.smoothed_rtt_ms.is_none();
        self.smoothed_rtt_ms = Some(match self.smoothed_rtt_ms {
            None => rtt_ms,
            Some(prev) => prev * 0.8 + rtt_ms * 0.2,
        });
        if first && rtt_ms < 15.0 {
            self.target_bps = 25_000_000u32.clamp(self.min_bps, self.max_bps);
        }
    }

    pub fn on_feedback(&mut self, loss_ratio: f64) {
        if !loss_ratio.is_finite() || loss_ratio < 0.0 {
            return;
        }
        if loss_ratio > 0.02 {
            let factor = (1.0 - 0.5 * loss_ratio.min(0.5)).max(0.55);
            let next = (f64::from(self.target_bps) * factor) as u32;
            self.target_bps = next.clamp(self.min_bps, self.max_bps);
        } else if loss_ratio < 0.005 {
            let next = (f64::from(self.target_bps) * 1.08) as u32;
            self.target_bps = next.clamp(self.min_bps, self.max_bps);
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn packetize_and_reassemble_out_of_order() {
        let mut pkt = FramePacketizer::new(DEFAULT_DATAGRAM_MTU);
        let mut depkt = FrameDepacketizer::new(4);

        let payload: Vec<u8> = (0..5000).map(|i| (i % 251) as u8).collect();
        let mut datagrams = pkt.packetize(
            VideoCodec::Hevc,
            ChromaSubsampling::Yuv444,
            123_456,
            true,
            &payload,
        );
        assert!(datagrams.len() >= 4);

        // Deliver in reverse order to test out-of-order reassembly.
        datagrams.reverse();
        let mut assembled = None;
        for d in &datagrams {
            if let Some(frame) = depkt.push_datagram(d).unwrap() {
                assembled = Some(frame);
            }
        }
        let frame = assembled.expect("frame should complete");
        assert_eq!(frame.data, payload);
        assert_eq!(frame.chroma, ChromaSubsampling::Yuv444);
        assert!(frame.keyframe);
    }

    #[test]
    fn newer_frame_evicts_incomplete_older_frame() {
        let mut pkt = FramePacketizer::new(DEFAULT_DATAGRAM_MTU);
        let mut depkt = FrameDepacketizer::new(4);

        let f1 = pkt.packetize(
            VideoCodec::Hevc,
            ChromaSubsampling::Yuv444,
            1000,
            true,
            &vec![1u8; 3000],
        );
        let f2 = pkt.packetize(
            VideoCodec::Hevc,
            ChromaSubsampling::Yuv444,
            2000,
            false,
            &vec![2u8; 500],
        );

        // Only first chunk of frame 1 arrives (rest lost).
        assert!(depkt.push_datagram(&f1[0]).unwrap().is_none());
        // Complete frame 2 arrives and must emit immediately without waiting for frame 1.
        let out = depkt
            .push_datagram(&f2[0])
            .unwrap()
            .expect("frame 2 emitted");
        assert_eq!(out.frame_id, 2);
        assert_eq!(out.data.len(), 500);
        // Late chunk of frame 1 is safely ignored.
        assert!(depkt.push_datagram(&f1[1]).unwrap().is_none());
    }

    #[test]
    fn lan_fast_start_and_loss_backoff() {
        let mut bwe = BandwidthEstimator::new(1_000_000, 60_000_000);
        bwe.on_rtt_sample(4.0);
        assert_eq!(bwe.target_bps(), 25_000_000);
        bwe.on_feedback(0.05);
        assert!(bwe.target_bps() < 25_000_000);
    }
}

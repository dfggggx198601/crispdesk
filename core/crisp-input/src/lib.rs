//! Cross-OS keyboard remapping and shortcut routing engine.
//!
//! Solves real-world cross-platform friction natively (e.g. controlling macOS
//! from a Windows keyboard with Ctrl <-> Cmd swap and single-tap Shift IME switch).

use crisp_proto::{KeyEventFrame, PlatformKind};

/// Modifier bitmask shared across wire frames and keymap transforms.
pub const MOD_SHIFT: u8 = 0x01;
pub const MOD_CTRL: u8 = 0x02;
pub const MOD_ALT: u8 = 0x04;
pub const MOD_META: u8 = 0x08;

/// Common USB HID keyboard usage codes (Usage Page 0x07).
pub mod hid {
    pub const KEY_C: u16 = 0x0006;
    pub const KEY_V: u16 = 0x0019;
    pub const SPACE: u16 = 0x002C;
    pub const BACKSPACE: u16 = 0x002A;
    pub const DELETE_FWD: u16 = 0x004C;
    pub const CTRL_LEFT: u16 = 0x00E0;
    pub const SHIFT_LEFT: u16 = 0x00E1;
    pub const ALT_LEFT: u16 = 0x00E2;
    pub const META_LEFT: u16 = 0x00E3;
    pub const CTRL_RIGHT: u16 = 0x00E4;
    pub const SHIFT_RIGHT: u16 = 0x00E5;
    pub const ALT_RIGHT: u16 = 0x00E6;
    pub const META_RIGHT: u16 = 0x00E7;
}

/// Keymap preset tailored to the local/remote OS pair.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct KeymapConfig {
    pub swap_ctrl_meta: bool,
    pub single_tap_shift_switches_ime: bool,
    pub shift_tap_max_ms: u64,
}

impl KeymapConfig {
    pub fn recommended(local: PlatformKind, remote: PlatformKind) -> Self {
        let cross_apple = matches!(
            (local, remote),
            (
                PlatformKind::Windows | PlatformKind::Linux,
                PlatformKind::MacOs
            ) | (
                PlatformKind::MacOs,
                PlatformKind::Windows | PlatformKind::Linux
            )
        );
        Self {
            swap_ctrl_meta: cross_apple,
            single_tap_shift_switches_ime: local == PlatformKind::Windows
                && remote == PlatformKind::MacOs,
            shift_tap_max_ms: 350,
        }
    }
}

#[derive(Debug, Clone, Copy)]
struct ShiftTapState {
    usage: u16,
    down_ms: u64,
    cancelled: bool,
}

/// Stateful remapper translating local hardware key events into remote wire frames.
#[derive(Debug, Clone)]
pub struct KeyMapper {
    config: KeymapConfig,
    shift_tap: Option<ShiftTapState>,
}

impl KeyMapper {
    pub fn new(config: KeymapConfig) -> Self {
        Self {
            config,
            shift_tap: None,
        }
    }

    pub fn cancel_tap(&mut self) {
        if let Some(st) = &mut self.shift_tap {
            st.cancelled = true;
        }
    }

    /// Processes a raw local key event and returns zero or more remote wire frames.
    pub fn process(&mut self, event: KeyEventFrame, now_ms: u64) -> Vec<KeyEventFrame> {
        let is_shift = event.hid_usage == hid::SHIFT_LEFT || event.hid_usage == hid::SHIFT_RIGHT;
        let mut emit_ime_toggle = false;

        if self.config.single_tap_shift_switches_ime {
            if event.down {
                let clean_mods = (event.modifiers & !MOD_SHIFT) == 0;
                if is_shift && !event.repeat && clean_mods {
                    if self.shift_tap.is_none() {
                        self.shift_tap = Some(ShiftTapState {
                            usage: event.hid_usage,
                            down_ms: now_ms,
                            cancelled: false,
                        });
                    } else {
                        self.cancel_tap();
                    }
                } else {
                    self.cancel_tap();
                }
            } else if let Some(st) = self.shift_tap {
                if event.hid_usage == st.usage {
                    self.shift_tap = None;
                    if !st.cancelled
                        && now_ms.saturating_sub(st.down_ms) <= self.config.shift_tap_max_ms
                    {
                        emit_ime_toggle = true;
                    }
                }
            }
        }

        let mapped = self.remap_single(event);
        let mut out = vec![mapped];

        if emit_ime_toggle {
            // Emit native macOS Control + Space (unswapped) to toggle input source.
            out.push(KeyEventFrame {
                down: true,
                modifiers: MOD_CTRL,
                repeat: false,
                hid_usage: hid::CTRL_LEFT,
            });
            out.push(KeyEventFrame {
                down: true,
                modifiers: MOD_CTRL,
                repeat: false,
                hid_usage: hid::SPACE,
            });
            out.push(KeyEventFrame {
                down: false,
                modifiers: MOD_CTRL,
                repeat: false,
                hid_usage: hid::SPACE,
            });
            out.push(KeyEventFrame {
                down: false,
                modifiers: 0,
                repeat: false,
                hid_usage: hid::CTRL_LEFT,
            });
        }

        out
    }

    fn remap_single(&self, mut event: KeyEventFrame) -> KeyEventFrame {
        if !self.config.swap_ctrl_meta {
            return event;
        }
        event.hid_usage = match event.hid_usage {
            hid::CTRL_LEFT => hid::META_LEFT,
            hid::CTRL_RIGHT => hid::META_RIGHT,
            hid::META_LEFT => hid::CTRL_LEFT,
            hid::META_RIGHT => hid::CTRL_RIGHT,
            other => other,
        };
        let has_ctrl = (event.modifiers & MOD_CTRL) != 0;
        let has_meta = (event.modifiers & MOD_META) != 0;
        event.modifiers &= !(MOD_CTRL | MOD_META);
        if has_ctrl {
            event.modifiers |= MOD_META;
        }
        if has_meta {
            event.modifiers |= MOD_CTRL;
        }
        event
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn win_to_mac_swaps_ctrl_and_meta() {
        let mut mapper = KeyMapper::new(KeymapConfig::recommended(
            PlatformKind::Windows,
            PlatformKind::MacOs,
        ));
        let out = mapper.process(
            KeyEventFrame {
                down: true,
                modifiers: MOD_CTRL,
                repeat: false,
                hid_usage: hid::KEY_C,
            },
            100,
        );
        assert_eq!(out.len(), 1);
        assert_eq!(out[0].modifiers, MOD_META);
        assert_eq!(out[0].hid_usage, hid::KEY_C);
    }

    #[test]
    fn single_tap_shift_triggers_mac_ctrl_space() {
        let mut mapper = KeyMapper::new(KeymapConfig::recommended(
            PlatformKind::Windows,
            PlatformKind::MacOs,
        ));
        let down = mapper.process(
            KeyEventFrame {
                down: true,
                modifiers: MOD_SHIFT,
                repeat: false,
                hid_usage: hid::SHIFT_LEFT,
            },
            1000,
        );
        assert_eq!(down.len(), 1);

        let up = mapper.process(
            KeyEventFrame {
                down: false,
                modifiers: 0,
                repeat: false,
                hid_usage: hid::SHIFT_LEFT,
            },
            1120,
        );
        // Shift keyup + Ctrl down + Space down + Space up + Ctrl up
        assert_eq!(up.len(), 5);
        assert_eq!(up[1].hid_usage, hid::CTRL_LEFT);
        assert_eq!(up[2].hid_usage, hid::SPACE);
        assert_eq!(up[2].modifiers, MOD_CTRL);
    }

    #[test]
    fn shift_chord_does_not_toggle_ime() {
        let mut mapper = KeyMapper::new(KeymapConfig::recommended(
            PlatformKind::Windows,
            PlatformKind::MacOs,
        ));
        mapper.process(
            KeyEventFrame {
                down: true,
                modifiers: MOD_SHIFT,
                repeat: false,
                hid_usage: hid::SHIFT_LEFT,
            },
            1000,
        );
        mapper.process(
            KeyEventFrame {
                down: true,
                modifiers: MOD_SHIFT,
                repeat: false,
                hid_usage: hid::KEY_C,
            },
            1050,
        );
        let up = mapper.process(
            KeyEventFrame {
                down: false,
                modifiers: 0,
                repeat: false,
                hid_usage: hid::SHIFT_LEFT,
            },
            1100,
        );
        assert_eq!(up.len(), 1);
    }
}

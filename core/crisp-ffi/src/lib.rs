//! Stable C-ABI / Flutter FFI boundary for CrispDesk core crates.

use crisp_proto::PROTOCOL_VERSION;

/// Returns the CrispDesk wire protocol version supported by this native library.
#[no_mangle]
pub extern "C" fn crisp_protocol_version() -> u16 {
    PROTOCOL_VERSION
}

/// Returns the default QUIC datagram MTU budget in bytes.
#[no_mangle]
pub extern "C" fn crisp_default_mtu() -> usize {
    crisp_transport::DEFAULT_DATAGRAM_MTU
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn abi_exports_valid_constants() {
        assert_eq!(crisp_protocol_version(), 1);
        assert_eq!(crisp_default_mtu(), 1200);
    }
}

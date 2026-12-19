//! Watch parties and live channels: the wire protocol (byte-compatible with Android 2.7.1), the
//! clock / drift / pacing decisions, the error wording and the WebSocket connection.

pub mod channels;
pub mod errors;
pub mod frame;
pub mod logic;
pub mod protocol;
pub mod room;
pub mod socket;

pub use channels::{
    ChannelError, ChannelItem, ChannelLimits, ChannelMode, ChannelNow, ChannelRow, ChannelSource,
    ChannelState,
};
pub use frame::{Obj, Val};
pub use logic::{ServerClock, SyncSession, drift, pacing, reconnect_delay_ms};
pub use protocol::*;

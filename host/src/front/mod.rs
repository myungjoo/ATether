//! Front-ends: where host traffic enters ATether (TUN interface, SOCKS5 proxy).

pub mod socks;
pub mod tun;

use tokio::sync::watch;

use crate::mux::Session;

/// The current session, if the phone is connected. Front-ends outlive sessions.
pub type SessionSlot = watch::Receiver<Option<Session>>;

pub fn current(slot: &SessionSlot) -> Option<Session> {
    slot.borrow().clone()
}

//! ATether host client: shares the phone's cellular connection with this computer. Every
//! connection is re-originated by the ATether phone app, so it travels as the app's own
//! traffic. See docs/design.md and docs/protocol.md in the repository.

pub mod app;
pub mod dns;
#[cfg(windows)]
pub mod elevate;
pub mod front;
pub mod identity;
pub mod link;
pub mod logfile;
pub mod mux;
pub mod netcfg;
pub mod proto;
#[cfg(any(windows, target_os = "macos"))]
pub mod ui;

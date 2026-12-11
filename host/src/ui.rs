//! Tray icon (Windows) / menu bar item (macOS): state, pairing code, throughput, session
//! totals, Connect/Disconnect and Quit. Runs the event loop on the main thread.

use std::sync::atomic::Ordering;
use std::sync::Arc;
use std::time::{Duration, Instant};

use tao::event::{Event, StartCause};
use tao::event_loop::{ControlFlow, EventLoopBuilder};
use tray_icon::menu::{Menu, MenuEvent, MenuItem, PredefinedMenuItem};
use tray_icon::{Icon, TrayIcon, TrayIconBuilder};

use crate::app::{Shared, State};

const TICK: Duration = Duration::from_millis(250);

struct Items {
    state: MenuItem,
    code: MenuItem,
    rate: MenuItem,
    totals: MenuItem,
    notice: MenuItem,
    toggle: MenuItem,
    quit: MenuItem,
}

/// Run the tray UI. `poll_exit` returns the exit code once the supervisor has stopped
/// (after Quit, or on a fatal error). Never returns: the event loop exits the process.
pub fn run(shared: Arc<Shared>, mut poll_exit: impl FnMut() -> Option<i32> + 'static) -> ! {
    let event_loop = EventLoopBuilder::new().build();
    let items = Items {
        state: MenuItem::new("ATether", false, None),
        code: MenuItem::new("", false, None),
        rate: MenuItem::new("", false, None),
        totals: MenuItem::new("", false, None),
        notice: MenuItem::new("", false, None),
        toggle: MenuItem::new("Disconnect", true, None),
        quit: MenuItem::new("Quit", true, None),
    };
    let mut tray: Option<TrayIcon> = None;
    let mut last_sample = (Instant::now(), 0u64, 0u64);

    event_loop.run(move |event, _, control_flow| {
        *control_flow = ControlFlow::WaitUntil(Instant::now() + TICK);
        if let Event::NewEvents(StartCause::Init) = event {
            // Created once the loop runs (required on macOS).
            let menu = Menu::new();
            for item in [
                &items.state,
                &items.code,
                &items.rate,
                &items.totals,
                &items.notice,
            ] {
                let _ = menu.append(item);
            }
            let _ = menu.append(&PredefinedMenuItem::separator());
            let _ = menu.append(&items.toggle);
            let _ = menu.append(&items.quit);
            match TrayIconBuilder::new()
                .with_menu(Box::new(menu))
                .with_tooltip("ATether")
                .with_icon(icon_for(&shared.state.borrow()))
                .build()
            {
                Ok(t) => tray = Some(t),
                Err(e) => tracing::error!("tray icon unavailable: {e}"),
            }
        }

        while let Ok(ev) = MenuEvent::receiver().try_recv() {
            if ev.id == *items.quit.id() {
                shared.request_quit();
            } else if ev.id == *items.toggle.id() {
                let on = !*shared.enabled.borrow();
                shared.set_enabled(on);
            }
        }

        if let Some(code) = poll_exit() {
            tray = None;
            *control_flow = ControlFlow::ExitWithCode(code);
            return;
        }

        if let Event::NewEvents(StartCause::ResumeTimeReached { .. }) = event {
            refresh(&items, tray.as_ref(), &shared, &mut last_sample);
        }
    })
}

fn refresh(
    items: &Items,
    tray: Option<&TrayIcon>,
    shared: &Shared,
    last: &mut (Instant, u64, u64),
) {
    let state = shared.state.borrow().clone();
    items.state.set_text(format!("ATether: {state}"));
    items.code.set_text(match &state {
        State::Pairing(code) => format!("Pairing code: {code}"),
        _ => String::new(),
    });
    let up = shared.stats.up.load(Ordering::Relaxed);
    let down = shared.stats.down.load(Ordering::Relaxed);
    let secs = last.0.elapsed().as_secs_f64();
    if secs >= 1.0 {
        let rate = |now: u64, before: u64| now.saturating_sub(before) as f64 * 8.0 / secs / 1e6;
        items.rate.set_text(format!(
            "↓ {:.1} Mbit/s   ↑ {:.1} Mbit/s",
            rate(down, last.2),
            rate(up, last.1)
        ));
        *last = (Instant::now(), up, down);
    }
    items.totals.set_text(format!(
        "Session: ↓ {}   ↑ {}",
        human_bytes(down),
        human_bytes(up)
    ));
    items
        .notice
        .set_text(shared.notice.borrow().clone().unwrap_or_default());
    items.toggle.set_text(if *shared.enabled.borrow() {
        "Disconnect"
    } else {
        "Connect"
    });
    if let Some(t) = tray {
        let _ = t.set_tooltip(Some(format!("ATether: {state}")));
        let _ = t.set_icon(Some(icon_for(&state)));
    }
}

pub fn human_bytes(n: u64) -> String {
    const UNITS: [&str; 5] = ["B", "KB", "MB", "GB", "TB"];
    let mut v = n as f64;
    let mut unit = 0;
    while v >= 1000.0 && unit < UNITS.len() - 1 {
        v /= 1000.0;
        unit += 1;
    }
    if unit == 0 {
        format!("{n} B")
    } else {
        format!("{v:.1} {}", UNITS[unit])
    }
}

/// A filled circle coloured by state.
fn icon_for(state: &State) -> Icon {
    let (r, g, b) = match state {
        State::Connected { .. } => (0x2e, 0xa0, 0x43),
        State::Pairing(_) | State::Searching(_) | State::Handshaking => (0xd4, 0x9b, 0x0b),
        State::Error(_) => (0xc9, 0x2a, 0x2a),
        State::Disabled => (0x80, 0x80, 0x80),
    };
    const SIZE: u32 = 32;
    let mut rgba = Vec::with_capacity((SIZE * SIZE * 4) as usize);
    let c = (SIZE as f32 - 1.0) / 2.0;
    for y in 0..SIZE {
        for x in 0..SIZE {
            let d = ((x as f32 - c).powi(2) + (y as f32 - c).powi(2)).sqrt();
            let alpha = ((c + 0.5 - d).clamp(0.0, 1.0) * 255.0) as u8;
            rgba.extend_from_slice(&[r, g, b, alpha]);
        }
    }
    Icon::from_rgba(rgba, SIZE, SIZE).expect("valid icon size")
}

#[cfg(test)]
mod tests {
    use super::human_bytes;

    #[test]
    fn formats_bytes() {
        assert_eq!(human_bytes(999), "999 B");
        assert_eq!(human_bytes(1_500_000), "1.5 MB");
        assert_eq!(human_bytes(2_000_000_000), "2.0 GB");
    }
}

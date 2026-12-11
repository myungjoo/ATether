//! USB link over Android Open Accessory (AOA). The host switches the phone into accessory
//! mode, then talks to the phone app over the accessory interface's bulk endpoints.
//!
//! On Windows the phone is normally bound to the MTP driver, which libusb cannot use. With
//! UsbDk installed, libusb reaches the phone anyway (in both modes) without replacing the
//! driver; otherwise WinUSB must be bound with Zadig.

use std::collections::HashMap;
use std::os::raw::c_int;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use std::time::{Duration, Instant};

use anyhow::{bail, Context as _};
use bytes::Bytes;
use rusb::{
    Context, Device, DeviceHandle, Direction, Recipient, RequestType, TransferType, UsbContext,
};
use tokio::sync::mpsc;

use super::{Link, LinkKind};

const AOA_VID: u16 = 0x18D1;
/// Accessory, and accessory + adb.
const AOA_PIDS: [u16; 2] = [0x2D00, 0x2D01];

/// Vendors whose devices are probed for AOA (Samsung, Google, LG, Motorola, Sony, HTC,
/// Huawei, Xiaomi, OnePlus, Oppo, Vivo).
pub const ANDROID_VIDS: [u16; 11] = [
    0x04E8, 0x18D1, 0x1004, 0x22B8, 0x0FCE, 0x0BB4, 0x12D1, 0x2717, 0x2A70, 0x22D9, 0x2D95,
];

const AOA_GET_PROTOCOL: u8 = 51;
const AOA_SEND_STRING: u8 = 52;
const AOA_START: u8 = 53;
const CONTROL_TIMEOUT: Duration = Duration::from_secs(1);
/// Read buffer: a multiple of 1024 (protocol §7).
const READ_BUF: usize = 16384;
const TRANSFER_TIMEOUT_MS: u32 = 500;
/// Don't probe the same device again for this long after a failed or successful switch.
const PROBE_BACKOFF: Duration = Duration::from_secs(30);

/// Interface classes of the MTP/PTP or vendor-specific (adb, Samsung gadget) functions a
/// phone exposes; a candidate needs at least one of them.
const PHONE_INTERFACE_CLASSES: [u8; 2] = [0xFF, 0x06];
/// Interface classes that mark a device as something other than a phone (audio, HID,
/// printer, mass storage, hub, video). Such devices are never opened, so that, for example,
/// a Samsung SSD is not grabbed through UsbDk. CDC (modem) interfaces are allowed: Samsung
/// phones expose one next to MTP.
const NON_PHONE_INTERFACE_CLASSES: [u8; 6] = [0x01, 0x03, 0x07, 0x08, 0x09, 0x0E];

/// The identifying strings sent to the phone; the app's accessory filter matches
/// manufacturer and model.
pub struct AccessoryStrings {
    pub serial: String,
}

impl AccessoryStrings {
    fn all(&self) -> [&str; 6] {
        [
            "ATether",
            "ATether Host",
            "ATether host client",
            "1",
            "https://github.com/myungjoo/ATether",
            &self.serial,
        ]
    }
}

pub struct UsbConnector {
    ctx: Context,
    vids: Vec<u16>,
    strings: AccessoryStrings,
    probed: HashMap<(u8, u8), Instant>,
}

impl UsbConnector {
    pub fn new(extra_vids: &[u16], strings: AccessoryStrings) -> anyhow::Result<UsbConnector> {
        let ctx = new_context()?;
        let mut vids = ANDROID_VIDS.to_vec();
        vids.extend_from_slice(extra_vids);
        Ok(UsbConnector {
            ctx,
            vids,
            strings,
            probed: HashMap::new(),
        })
    }

    /// One scan: open a phone already in accessory mode, or switch a candidate phone into
    /// accessory mode (it then re-enumerates and is opened on a later scan).
    pub fn try_connect(&mut self) -> anyhow::Result<Option<Link>> {
        let devices = self.ctx.devices().context("listing USB devices")?;
        for dev in devices.iter() {
            let Ok(desc) = dev.device_descriptor() else {
                continue;
            };
            if desc.vendor_id() == AOA_VID && AOA_PIDS.contains(&desc.product_id()) {
                match open_accessory(&dev) {
                    Ok(link) => return Ok(Some(link)),
                    Err(e) => {
                        tracing::warn!("phone in accessory mode, but it cannot be opened: {e:#}")
                    }
                }
            }
        }
        self.probed.retain(|_, t| t.elapsed() < PROBE_BACKOFF);
        for dev in devices.iter() {
            let Ok(desc) = dev.device_descriptor() else {
                continue;
            };
            let key = (dev.bus_number(), dev.address());
            if !self.vids.contains(&desc.vendor_id())
                || self.probed.contains_key(&key)
                || !looks_like_phone(&dev)
            {
                continue;
            }
            self.probed.insert(key, Instant::now());
            match switch_to_accessory(&dev, &self.strings) {
                Ok(()) => tracing::info!(
                    "switched {:04x}:{:04x} to accessory mode",
                    desc.vendor_id(),
                    desc.product_id()
                ),
                Err(e) => tracing::debug!(
                    "{:04x}:{:04x}: no AOA: {e:#}",
                    desc.vendor_id(),
                    desc.product_id()
                ),
            }
        }
        Ok(None)
    }
}

#[cfg(windows)]
fn new_context() -> anyhow::Result<Context> {
    match Context::with_options(&[rusb::UsbOption::use_usbdk()]) {
        Ok(ctx) => Ok(ctx),
        Err(e) => {
            tracing::warn!(
                "UsbDk is not available ({e}); a phone bound to the Windows MTP driver cannot be reached. \
                 Install UsbDk (https://github.com/daynix/UsbDk/releases), or bind WinUSB with Zadig."
            );
            Ok(Context::new()?)
        }
    }
}

#[cfg(not(windows))]
fn new_context() -> anyhow::Result<Context> {
    Ok(Context::new()?)
}

fn looks_like_phone(dev: &Device<Context>) -> bool {
    let Ok(config) = dev.active_config_descriptor() else {
        return false;
    };
    let classes: Vec<u8> = config
        .interfaces()
        .flat_map(|i| i.descriptors())
        .map(|d| d.class_code())
        .collect();
    classes.iter().any(|c| PHONE_INTERFACE_CLASSES.contains(c))
        && !classes
            .iter()
            .any(|c| NON_PHONE_INTERFACE_CLASSES.contains(c))
}

fn switch_to_accessory(dev: &Device<Context>, strings: &AccessoryStrings) -> anyhow::Result<()> {
    let h = dev.open().context("opening device")?;
    let rt_in = rusb::request_type(Direction::In, RequestType::Vendor, Recipient::Device);
    let rt_out = rusb::request_type(Direction::Out, RequestType::Vendor, Recipient::Device);
    let mut version = [0u8; 2];
    let n = h.read_control(rt_in, AOA_GET_PROTOCOL, 0, 0, &mut version, CONTROL_TIMEOUT)?;
    if n != 2 || u16::from_le_bytes(version) == 0 {
        bail!("AOA not supported");
    }
    for (index, s) in strings.all().iter().enumerate() {
        let mut data = s.as_bytes().to_vec();
        data.push(0);
        h.write_control(
            rt_out,
            AOA_SEND_STRING,
            0,
            index as u16,
            &data,
            CONTROL_TIMEOUT,
        )?;
    }
    h.write_control(rt_out, AOA_START, 0, 0, &[], CONTROL_TIMEOUT)?;
    Ok(())
}

fn open_accessory(dev: &Device<Context>) -> anyhow::Result<Link> {
    let config = dev.active_config_descriptor()?;
    let iface = config
        .interfaces()
        .next()
        .and_then(|i| i.descriptors().next())
        .context("accessory has no interface")?;
    let mut ep_in = None;
    let mut ep_out = None;
    for ep in iface.endpoint_descriptors() {
        if ep.transfer_type() == TransferType::Bulk {
            match ep.direction() {
                Direction::In => ep_in = Some(ep.address()),
                Direction::Out => ep_out = Some(ep.address()),
            }
        }
    }
    let (Some(ep_in), Some(ep_out)) = (ep_in, ep_out) else {
        bail!("accessory has no bulk endpoints")
    };

    let handle = dev.open().context("opening accessory")?;
    let _ = handle.set_auto_detach_kernel_driver(true);
    handle
        .claim_interface(iface.interface_number())
        .context("claiming accessory interface")?;
    let handle = Arc::new(handle);
    let stop = Arc::new(AtomicBool::new(false));
    let (in_tx, in_rx) = mpsc::channel::<Bytes>(64);
    let (out_tx, out_rx) = mpsc::channel::<Bytes>(16);
    {
        let (handle, stop) = (handle.clone(), stop.clone());
        std::thread::Builder::new()
            .name("usb-read".into())
            .spawn(move || read_loop(&handle, ep_in, in_tx, &stop))?;
    }
    std::thread::Builder::new()
        .name("usb-write".into())
        .spawn(move || write_loop(&handle, ep_out, out_rx, &stop))?;
    tracing::info!(
        "opened phone in accessory mode (bus {} address {})",
        dev.bus_number(),
        dev.address()
    );
    Ok(Link {
        kind: LinkKind::Usb,
        description: format!("USB bus {} address {}", dev.bus_number(), dev.address()),
        rx: in_rx,
        tx: out_tx,
    })
}

/// `libusb_bulk_transfer` directly, so bytes received before a timeout are kept.
fn bulk(handle: &DeviceHandle<Context>, ep: u8, buf: *mut u8, len: usize) -> (c_int, usize) {
    let mut transferred: c_int = 0;
    // SAFETY: `buf` points to `len` valid bytes owned by the caller for the duration of the
    // call, and the handle stays open while the Arc is held.
    let rc = unsafe {
        libusb1_sys::libusb_bulk_transfer(
            handle.as_raw(),
            ep,
            buf,
            len as c_int,
            &mut transferred,
            TRANSFER_TIMEOUT_MS,
        )
    };
    (rc, transferred.max(0) as usize)
}

fn read_loop(handle: &DeviceHandle<Context>, ep: u8, tx: mpsc::Sender<Bytes>, stop: &AtomicBool) {
    let mut buf = vec![0u8; READ_BUF];
    while !stop.load(Ordering::Relaxed) && !tx.is_closed() {
        let (rc, n) = bulk(handle, ep, buf.as_mut_ptr(), buf.len());
        if n > 0 && tx.blocking_send(Bytes::copy_from_slice(&buf[..n])).is_err() {
            break;
        }
        match rc {
            0
            | libusb1_sys::constants::LIBUSB_ERROR_TIMEOUT
            | libusb1_sys::constants::LIBUSB_ERROR_INTERRUPTED => {}
            rc => {
                tracing::info!("USB link ended (read error {rc})");
                break;
            }
        }
    }
    stop.store(true, Ordering::Relaxed);
}

fn write_loop(
    handle: &DeviceHandle<Context>,
    ep: u8,
    mut rx: mpsc::Receiver<Bytes>,
    stop: &AtomicBool,
) {
    while let Some(chunk) = rx.blocking_recv() {
        let mut data = chunk.to_vec();
        let mut off = 0;
        while off < data.len() {
            if stop.load(Ordering::Relaxed) || rx.is_closed() {
                return;
            }
            let (rc, n) = bulk(handle, ep, data[off..].as_mut_ptr(), data.len() - off);
            off += n;
            match rc {
                0
                | libusb1_sys::constants::LIBUSB_ERROR_TIMEOUT
                | libusb1_sys::constants::LIBUSB_ERROR_INTERRUPTED => {}
                rc => {
                    tracing::info!("USB link ended (write error {rc})");
                    stop.store(true, Ordering::Relaxed);
                    return;
                }
            }
        }
    }
    stop.store(true, Ordering::Relaxed);
}

//! macOS: routes with `route`, DNS with a `scutil` service entry that overrides the primary
//! service (the approach of vpnc-script).

use super::{run, run_logged, NetConfig, ROUTES_V4, ROUTES_V6};
use crate::front::tun::{DNS_ADDR, TUN_ADDR};

const SERVICE: &str = "State:/Network/Service/ATether";

pub(super) fn up(cfg: &NetConfig, ipv6: bool) -> anyhow::Result<()> {
    for net in ROUTES_V4 {
        run(
            "route",
            &["-n", "add", "-net", net, "-interface", &cfg.if_name],
            None,
        )?;
    }
    if ipv6 {
        for net in ROUTES_V6 {
            run(
                "route",
                &["-n", "add", "-inet6", net, "-interface", &cfg.if_name],
                None,
            )?;
        }
    }
    let script = format!(
        "d.init\n\
         d.add ServerAddresses * {DNS_ADDR}\n\
         set {SERVICE}/DNS\n\
         d.init\n\
         d.add Addresses * {TUN_ADDR}\n\
         d.add SubnetMasks * 255.255.255.0\n\
         d.add InterfaceName {iface}\n\
         d.add Router {TUN_ADDR}\n\
         d.add OverridePrimary # 1\n\
         set {SERVICE}/IPv4\n\
         quit\n",
        iface = cfg.if_name
    );
    run("scutil", &[], Some(&script))?;
    tracing::info!("routes and DNS now go through {}", cfg.if_name);
    Ok(())
}

pub(super) fn down(cfg: &NetConfig, ipv6: bool) {
    run_logged(
        "scutil",
        &[],
        Some(&format!(
            "remove {SERVICE}/IPv4\nremove {SERVICE}/DNS\nquit\n"
        )),
    );
    for net in ROUTES_V4 {
        run_logged(
            "route",
            &["-n", "delete", "-net", net, "-interface", &cfg.if_name],
            None,
        );
    }
    if ipv6 {
        for net in ROUTES_V6 {
            run_logged(
                "route",
                &["-n", "delete", "-inet6", net, "-interface", &cfg.if_name],
                None,
            );
        }
    }
}

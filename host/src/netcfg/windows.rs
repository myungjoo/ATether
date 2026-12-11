//! Windows: routes and DNS through `netsh`, non-persistent (`store=active`), so they also
//! disappear when the Wintun adapter is removed.

use super::{run, run_logged, NetConfig, ROUTES_V4, ROUTES_V6};
use crate::front::tun::DNS_ADDR;

pub(super) fn up(cfg: &NetConfig, ipv6: bool) -> anyhow::Result<()> {
    let iface = format!("interface={}", cfg.if_index);
    for prefix in ROUTES_V4 {
        let prefix = format!("prefix={prefix}");
        run(
            "netsh",
            &[
                "interface",
                "ipv4",
                "add",
                "route",
                &prefix,
                &iface,
                "nexthop=0.0.0.0",
                "metric=0",
                "store=active",
            ],
            None,
        )?;
    }
    if ipv6 {
        for prefix in ROUTES_V6 {
            let prefix = format!("prefix={prefix}");
            run(
                "netsh",
                &[
                    "interface",
                    "ipv6",
                    "add",
                    "route",
                    &prefix,
                    &iface,
                    "nexthop=::",
                    "metric=0",
                    "store=active",
                ],
                None,
            )?;
        }
    }
    let name = format!("name={}", cfg.if_index);
    let addr = format!("address={DNS_ADDR}");
    run(
        "netsh",
        &[
            "interface",
            "ipv4",
            "set",
            "dnsservers",
            &name,
            "source=static",
            &addr,
            "register=none",
            "validate=no",
        ],
        None,
    )?;
    tracing::info!("routes and DNS now go through {}", cfg.if_name);
    Ok(())
}

pub(super) fn down(cfg: &NetConfig, ipv6: bool) {
    let iface = format!("interface={}", cfg.if_index);
    for prefix in ROUTES_V4 {
        let prefix = format!("prefix={prefix}");
        run_logged(
            "netsh",
            &[
                "interface",
                "ipv4",
                "delete",
                "route",
                &prefix,
                &iface,
                "nexthop=0.0.0.0",
                "store=active",
            ],
            None,
        );
    }
    if ipv6 {
        for prefix in ROUTES_V6 {
            let prefix = format!("prefix={prefix}");
            run_logged(
                "netsh",
                &[
                    "interface",
                    "ipv6",
                    "delete",
                    "route",
                    &prefix,
                    &iface,
                    "nexthop=::",
                    "store=active",
                ],
                None,
            );
        }
    }
    let name = format!("name={}", cfg.if_index);
    run_logged(
        "netsh",
        &[
            "interface",
            "ipv4",
            "set",
            "dnsservers",
            &name,
            "source=static",
            "address=none",
            "register=none",
            "validate=no",
        ],
        None,
    );
}

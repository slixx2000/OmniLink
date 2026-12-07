//! `omnilinkd status`: the running daemon's state as one JSON object for a
//! status bar, in the Waybar custom-module shape
//! `{"text", "tooltip", "class", "percentage"?}`.
//!
//! `class` is one of `stopped` (no daemon), `unpaired`, `disconnected`
//! (paired, none connected), `connected` or `charging`. The text shows the
//! first connected phone; the tooltip lists every paired one.

use crate::{battery::Reading, dbus};
use serde_json::{Value, json};

const PHONE: &str = "\u{f011c}"; // nf-md-cellphone
const BOLT: &str = "\u{f140b}"; // nf-md-lightning_bolt

pub struct Phone {
    pub name: String,
    pub connected: bool,
    pub battery: Option<Reading>,
}

/// Asks the daemon on `bus`; no bus or no daemon gives `class: stopped`.
pub async fn query(bus: Option<&zbus::Connection>) -> Value {
    let phones = match bus {
        Some(bus) => phones(bus).await.ok(),
        None => None,
    };
    render(phones.as_deref())
}

async fn phones(bus: &zbus::Connection) -> zbus::Result<Vec<Phone>> {
    let (dest, path, iface) = (Some(dbus::NAME), dbus::PATH, Some(dbus::INTERFACE));
    let reply = bus.call_method(dest, path, iface, "Devices", &()).await?;
    let devices: Vec<(String, String, bool)> = reply.body().deserialize()?;
    let mut phones = Vec::new();
    for (id, name, connected) in devices {
        let mut battery = None;
        if connected {
            let reply = bus.call_method(dest, path, iface, "Battery", &id).await?;
            let (known, percent, charging): (bool, u32, bool) = reply.body().deserialize()?;
            battery = known.then_some(Reading { percent, charging });
        }
        phones.push(Phone {
            name,
            connected,
            battery,
        });
    }
    Ok(phones)
}

/// `None`: the daemon is not running.
pub fn render(phones: Option<&[Phone]>) -> Value {
    let Some(phones) = phones else {
        return json!({"text": "", "tooltip": "OmniLink daemon is not running", "class": "stopped"});
    };
    if phones.is_empty() {
        return json!({"text": "", "tooltip": "No paired phone", "class": "unpaired"});
    }
    let describe = |phone: &Phone| match (phone.connected, phone.battery) {
        (false, _) => "not connected".to_string(),
        (true, None) => "connected".to_string(),
        (true, Some(r)) if r.charging => format!("{}%, charging", r.percent),
        (true, Some(r)) => format!("{}%", r.percent),
    };
    let tooltip: Vec<_> = phones
        .iter()
        .map(|phone| format!("{}: {}", phone.name, describe(phone)))
        .collect();
    let tooltip = tooltip.join("\n");
    let Some(first) = phones.iter().find(|phone| phone.connected) else {
        return json!({"text": PHONE, "tooltip": tooltip, "class": "disconnected"});
    };
    match first.battery {
        None => json!({"text": PHONE, "tooltip": tooltip, "class": "connected"}),
        Some(r) => json!({
            "text": format!("{PHONE} {}%{}", r.percent, if r.charging { BOLT } else { "" }),
            "tooltip": tooltip,
            "class": if r.charging { "charging" } else { "connected" },
            "percentage": r.percent,
        }),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn phone(name: &str, connected: bool, battery: Option<(u32, bool)>) -> Phone {
        Phone {
            name: name.into(),
            connected,
            battery: battery.map(|(percent, charging)| Reading { percent, charging }),
        }
    }

    #[test]
    fn renders_each_state() {
        assert_eq!(render(None)["class"], "stopped");
        assert_eq!(render(Some(&[]))["class"], "unpaired");
        let away = [phone("Pixel", false, None)];
        assert_eq!(
            render(Some(&away)),
            json!({"text": PHONE, "tooltip": "Pixel: not connected", "class": "disconnected"})
        );
        let fresh = [phone("Pixel", true, None)];
        assert_eq!(render(Some(&fresh))["class"], "connected");
        assert!(render(Some(&fresh)).get("percentage").is_none());

        // The first connected phone is shown; all are listed.
        let two = [
            phone("Old", false, None),
            phone("Pixel", true, Some((85, true))),
            phone("Tab", true, Some((40, false))),
        ];
        assert_eq!(
            render(Some(&two)),
            json!({
                "text": format!("{PHONE} 85%{BOLT}"),
                "tooltip": "Old: not connected\nPixel: 85%, charging\nTab: 40%",
                "class": "charging",
                "percentage": 85,
            })
        );
    }
}

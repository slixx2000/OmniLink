//! `omnilinkd status`: the running daemon's state as one JSON object for a
//! status bar, in the Waybar custom-module shape
//! `{"text", "tooltip", "class", "percentage"?}`.
//!
//! `class` is one of `stopped` (no daemon), `unpaired`, `disconnected`
//! (paired, none connected), `connected` or `charging`. The text shows the
//! first connected phone; the tooltip lists every paired one. `phones` (absent
//! when stopped) lists every paired phone with its id, connection, battery,
//! clipboard sync, remote input setting, whether it is controlling this
//! computer or viewing its screens now, agent task setting, whether an agent task it started
//! runs and presence lock, for richer clients such as the Omarchy popup.

use crate::{battery::Reading, dbus};
use serde_json::{Value, json};

const PHONE: &str = "\u{f011c}"; // nf-md-cellphone
const BOLT: &str = "\u{f140b}"; // nf-md-lightning_bolt

#[derive(Default)]
pub struct Phone {
    pub id: String,
    pub name: String,
    pub connected: bool,
    pub battery: Option<Reading>,
    pub clipboard: bool,
    pub controlling: bool,
    /// Its microphone is a microphone here now (feature 5.2).
    pub microphone: bool,
    /// Its camera is a camera here now (feature 5.1).
    pub camera: bool,
    pub agent_task: bool,
    /// It is viewing this computer's screens now (feature 7.7).
    pub viewing: bool,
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
    // A daemon older than a method, or a phone gone meanwhile: false.
    let flag = async |method: &str, id: &str| -> bool {
        match bus.call_method(dest, path, iface, method, &id).await {
            Ok(reply) => reply.body().deserialize().unwrap_or(false),
            Err(_) => false,
        }
    };
    let mut phones = Vec::new();
    for (id, name, connected) in devices {
        let mut phone = Phone {
            connected,
            ..Phone::default()
        };
        if connected {
            let reply = bus.call_method(dest, path, iface, "Battery", &id).await?;
            let (known, percent, charging): (bool, u32, bool) = reply.body().deserialize()?;
            phone.battery = known.then_some(Reading { percent, charging });
            let reply = bus.call_method(dest, path, iface, "Clipboard", &id).await?;
            phone.clipboard = reply.body().deserialize()?;
            phone.controlling = flag("Controlling", &id).await;
            phone.microphone = flag("Microphone", &id).await;
            phone.camera = flag("Camera", &id).await;
            phone.agent_task = flag("AgentTaskRunning", &id).await;
            phone.viewing = flag("Viewing", &id).await;
        }
        phones.push(Phone { id, name, ..phone });
    }
    Ok(phones)
}

/// `None`: the daemon is not running.
pub fn render(phones: Option<&[Phone]>) -> Value {
    let mut value = summary(phones);
    if let Some(phones) = phones {
        let list: Vec<_> = phones
            .iter()
            .map(|phone| {
                json!({
                    "id": phone.id,
                    "name": phone.name,
                    "connected": phone.connected,
                    "percentage": phone.battery.map(|r| r.percent),
                    "charging": phone.battery.is_some_and(|r| r.charging),
                    "clipboard": phone.clipboard,
                    "controlling": phone.controlling,
                    "microphone": phone.microphone,
                    "camera": phone.camera,
                    "agent_task": phone.agent_task,
                    "viewing": phone.viewing,
                })
            })
            .collect();
        value["phones"] = list.into();
    }
    value
}

fn summary(phones: Option<&[Phone]>) -> Value {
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
            id: format!("id-{name}"),
            name: name.into(),
            connected,
            battery: battery.map(|(percent, charging)| Reading { percent, charging }),
            clipboard: connected,
            controlling: connected,
            microphone: connected,
            camera: !connected,
            agent_task: !connected,
            viewing: connected,
        }
    }

    /// The summary without the per-phone list.
    fn bar(phones: Option<&[Phone]>) -> Value {
        let mut value = render(phones);
        value.as_object_mut().unwrap().remove("phones");
        value
    }

    #[test]
    fn renders_each_state() {
        assert_eq!(bar(None)["class"], "stopped");
        assert_eq!(bar(Some(&[]))["class"], "unpaired");
        let away = [phone("Pixel", false, None)];
        assert_eq!(
            bar(Some(&away)),
            json!({"text": PHONE, "tooltip": "Pixel: not connected", "class": "disconnected"})
        );
        let fresh = [phone("Pixel", true, None)];
        assert_eq!(bar(Some(&fresh))["class"], "connected");
        assert!(bar(Some(&fresh)).get("percentage").is_none());

        // The first connected phone is shown; all are listed.
        let two = [
            phone("Old", false, None),
            phone("Pixel", true, Some((85, true))),
            phone("Tab", true, Some((40, false))),
        ];
        assert_eq!(
            bar(Some(&two)),
            json!({
                "text": format!("{PHONE} 85%{BOLT}"),
                "tooltip": "Old: not connected\nPixel: 85%, charging\nTab: 40%",
                "class": "charging",
                "percentage": 85,
            })
        );
    }

    #[test]
    fn lists_every_phone() {
        assert!(render(None).get("phones").is_none());
        assert_eq!(render(Some(&[]))["phones"], json!([]));
        let two = [
            phone("Old", false, None),
            phone("Pixel", true, Some((85, true))),
        ];
        assert_eq!(
            render(Some(&two))["phones"],
            json!([
                {"id": "id-Old", "name": "Old", "connected": false, "percentage": null,
                 "charging": false, "clipboard": false,
                 "controlling": false, "microphone": false, "camera": true, "agent_task": true,
                 "viewing": false},
                {"id": "id-Pixel", "name": "Pixel", "connected": true, "percentage": 85,
                 "charging": true, "clipboard": true,
                 "controlling": true, "microphone": true, "camera": false, "agent_task": false,
                 "viewing": true},
            ])
        );
    }
}

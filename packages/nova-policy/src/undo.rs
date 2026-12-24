//! Which finished actions can be undone, and how (the Undo button under a reply).
//!
//! Only actions with a safe, exact inverse: the torch, and an on/off system toggle. The inverse runs through the
//! normal tool path, so a toggle's undo still asks first like any toggle. Alarms and timers are not here: the host
//! tools can't cancel them. Brightness and volume are not here: the old level isn't known.

use nova_types::ToolCall;

/// An inverse call and the button's words.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Undo {
    /// "Undo torch", "Undo Wi-Fi".
    pub label: String,
    pub call: ToolCall,
}

/// The undo for `call` once it ran and changed the phone, or `None` when it has no safe inverse.
pub fn undo_for(call: &ToolCall) -> Option<Undo> {
    match call.tool.as_str() {
        "flashlight" => {
            let state = call.args.get("state")?.trim().to_ascii_lowercase();
            let inverse = match state.as_str() {
                "on" => "off",
                "off" => "on",
                _ => return None,
            };
            Some(Undo {
                label: "Undo torch".to_string(),
                call: ToolCall {
                    tool: "flashlight".to_string(),
                    args: [("state".to_string(), inverse.to_string())].into(),
                },
            })
        }
        "toggle" => {
            let setting = call.args.get("setting")?.trim().to_ascii_lowercase();
            let label = toggle_name(&setting)?;
            let on = call.args.get("on")?.trim().to_ascii_lowercase();
            let inverse = match on.as_str() {
                "true" => "false",
                "false" => "true",
                _ => return None,
            };
            Some(Undo {
                label: format!("Undo {label}"),
                call: ToolCall {
                    tool: "toggle".to_string(),
                    args: [
                        ("setting".to_string(), setting),
                        ("on".to_string(), inverse.to_string()),
                    ]
                    .into(),
                },
            })
        }
        _ => None,
    }
}

fn toggle_name(setting: &str) -> Option<&'static str> {
    Some(match setting {
        "wifi" => "Wi-Fi",
        "bluetooth" => "Bluetooth",
        "mobile_data" => "mobile data",
        "dark_mode" => "dark mode",
        "dnd" => "Do Not Disturb",
        "rotation" => "auto-rotate",
        "silent" => "silent mode",
        "vibrate" => "vibrate",
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn call(tool: &str, args: &[(&str, &str)]) -> ToolCall {
        ToolCall {
            tool: tool.to_string(),
            args: args
                .iter()
                .map(|(k, v)| ((*k).to_string(), (*v).to_string()))
                .collect(),
        }
    }

    #[test]
    fn torch_and_toggles_flip() {
        let u = undo_for(&call("flashlight", &[("state", "on")])).unwrap();
        assert_eq!(u.label, "Undo torch");
        assert_eq!(u.call, call("flashlight", &[("state", "off")]));
        let u = undo_for(&call("toggle", &[("setting", "wifi"), ("on", "false")])).unwrap();
        assert_eq!(u.label, "Undo Wi-Fi");
        assert_eq!(
            u.call,
            call("toggle", &[("setting", "wifi"), ("on", "true")])
        );
    }

    #[test]
    fn others_have_no_undo() {
        assert!(undo_for(&call("set_alarm", &[("time", "7:00")])).is_none());
        assert!(undo_for(&call("set_timer", &[("seconds", "60")])).is_none());
        assert!(undo_for(&call("display_sound", &[("action", "brightness_up")])).is_none());
        assert!(undo_for(&call("message", &[("to", "Mom")])).is_none());
        assert!(undo_for(&call("flashlight", &[("state", "blink")])).is_none());
        assert!(undo_for(&call("toggle", &[("setting", "airplane"), ("on", "true")])).is_none());
    }

    #[test]
    fn the_undo_of_an_undo_is_the_original() {
        let first = call("toggle", &[("setting", "dnd"), ("on", "true")]);
        let back = undo_for(&undo_for(&first).unwrap().call).unwrap();
        assert_eq!(back.call, first);
    }
}

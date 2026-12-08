-- OmniLink keybindings for Hyprland on Omarchy (feature 3.5).
-- bin/install links this file to ~/.config/hypr/omnilink.lua and loads it from
-- ~/.config/hypr/bindings.lua with: pcall(require, "hypr.omnilink")
-- Delete that line to drop every binding below.
--
-- Each command talks to the running daemon over D-Bus (`omnilinkd ...`) and
-- shows its last line of output as a notification, so a key press always
-- says what happened ("Ringing Pixel", "no device is connected", ...).
-- With several phones connected, add the phone's id prefix after the command.

local function phone(keys, description, command)
  -- Nothing to say (a cancelled file chooser) posts nothing.
  o.bind(keys, description, "sh -c 'r=$(" .. command .. " 2>&1 | tail -n1); [ -n \"$r\" ] && notify-send -a OmniLink -i omnilink -t 4000 \"$r\"'")
end

phone("SUPER + CTRL + ALT + P", "Ring phone", "omnilinkd ring")
phone("SUPER + CTRL + ALT + I", "Send last screenshot to phone", "omnilinkd send-screenshot")
phone("SUPER + CTRL + ALT + V", "Send copied link to phone", "omnilinkd send-link \"$(wl-paste -n)\"")
phone("SUPER + CTRL + ALT + A", "Send a file to phone",
  "f=$(omarchy-file-select --title \"Send to phone\") && omnilinkd send-file \"$f\"")

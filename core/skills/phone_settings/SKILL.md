---
name: Phone settings
description: Turn phone settings on or off, adjust brightness or volume, toggle the flashlight, or open a settings page.
tools: toggle, display_sound, flashlight, open_settings
triggers: wifi, wi-fi, bluetooth, dark mode, mobile data, data, airplane, hotspot, hotspots, rotate, auto-rotate, rotation, do not disturb, dnd, silent, vibrate, turn on, turn off, settings, flashlight, torch, bright, brighter, brightest, brightness, brighten, dim, dimmer, dimming, screen light, volume, louder, quieter, softer, mute, muted, unmute
---
1. For Wi-Fi, Bluetooth, dark mode, mobile data, DND, rotation, silent or vibrate, call toggle with setting and on (true or false).
2. For brightness or volume, call display_sound with action (brightness_up, brightness_down, brightness_set, volume_up, volume_down, volume_set, mute), level (0-100) for _set, and stream (media or alarm).
3. For the torch or flashlight, call flashlight with state (on or off).
4. To open a settings screen (or airplane mode / hotspot), call open_settings with page.
Example, user: set brightness to 40% -> call display_sound with action=brightness_set and level=40.
Reply in one short sentence saying what you changed.

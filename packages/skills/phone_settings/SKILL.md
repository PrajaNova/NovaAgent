---
name: Phone settings
description: Flashlight, brightness, volume, and settings toggles on or off, or open a settings page.
tools: flashlight, display_sound, toggle, open_settings, device_info
examples: lower panel luminance slightly | switch on the rear torch | enable do not disturb mode | jump to bluetooth settings screen | yo turn on flaslight | turn blutooth off pls | crank volum up | set brightnes to half | switch wifi off right now | open hotspot setings page | mute media audio | disable screen rotaton
search: torch | phone lamp | back light | rear flash | screen brightness | media volume | alarm volume | wifi switch | bluetooth toggle | dnd switch | dark appearance | open settings page | flahlight | brigtness
---
1. For Wi-Fi, Bluetooth, dark mode, mobile data, DND, rotation, silent or vibrate, call toggle with setting and on (true or false).
2. For brightness or volume, call display_sound with action brightness_up, brightness_down, brightness_set, volume_up, volume_down, volume_set or mute, level (0-100) for _set, and stream (media or alarm).
3. For the torch or flashlight, call flashlight with state on or off.
4. To open a settings screen (or airplane mode / hotspot), call open_settings with page.
5. For battery, storage or Android version, call device_info.
Example, user: set brightness to 40% -> call display_sound with action=brightness_set and level=40.
Reply in one short sentence saying what you changed.

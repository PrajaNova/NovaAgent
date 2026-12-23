---
name: Phone settings
description: Flashlight, brightness, volume, and settings toggles on or off, or open a settings page.
tools: phone_settings
---
1. For Wi-Fi, Bluetooth, dark mode, mobile data, DND, rotation, silent or vibrate, call phone_settings with action turn_on or turn_off and setting.
2. For brightness or volume, call phone_settings with action brightness_up, brightness_down, brightness_set, volume_up, volume_down, volume_set or mute, level (0-100) for _set, and stream (media or alarm).
3. For the torch or flashlight, call phone_settings with action flashlight_on or flashlight_off.
4. To open a settings screen (or airplane mode / hotspot), call phone_settings with action open_page and page.
5. For battery, storage or Android version, use action info.
Example, user: set brightness to 40% -> call phone_settings with action=brightness_set and level=40.
Reply in one short sentence saying what you changed.

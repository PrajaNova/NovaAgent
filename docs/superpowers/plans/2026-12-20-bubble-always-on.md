# Brief for agy: the voice bubble is always there

Owner decision, 2026-12-20 (see `AGENTS.md`): the bubble shows over every other app whenever NovaAgent is not in front, not only after NovaAgent opens an app. Only dragging it onto the ✕ closes it, until the user next leaves NovaAgent. Independent of the turn-loop brief (`2026-12-20-chat-bubble-one-loop.md`); do this one separately.

## Today

`BubbleOverlay.on` becomes true only in `onAppOpened`, which runs when a NovaAgent tool opens an app (`Screen.appOpened()`). `MainActivity.onResume` hides it (`Bridge.hideBubble()` → `onHostResumed`). Dragging onto the ✕ calls `hideByUser()` (`on = false`).

## Change

1. When NovaAgent leaves the front (`MainActivity.onStop`), turn the bubble on: a `Bridge.showBubble()` next to `hideBubble()` that calls the overlay's `onAppOpened(null)` (or rename it `turnOn`; one function, not two). Keep `syncVisibility()` as it is: still hidden inside NovaAgent and in denied apps.
2. When the accessibility service starts (`AppGraph.attachBubbleOverlay`, which also covers a phone restart), the bubble starts on.
3. `hideByUser()` stays the only way to turn it off. It comes back the next time NovaAgent goes to the background.
4. Keeping it running needs no new service: the bubble is a `TYPE_ACCESSIBILITY_OVERLAY` window of the accessibility service, which Android keeps alive while it is enabled. Without accessibility the bubble cannot show at all; leave that as it is.
5. Update `docs/features/27-voice-bubble.md`: "it stays closed until NovaAgent next opens an app" becomes "until the user next leaves NovaAgent", and the bubble shows whenever NovaAgent is not in front.

No new dependencies, settings or permissions.

## Done when (Claude checks on the S22 Ultra)

1. Open NovaAgent, press Home: the bubble shows on the home screen and in any app.
2. Drag it onto the ✕: it is gone, also after opening other apps.
3. Open NovaAgent and press Home again: it is back.
4. Restart the phone: the bubble shows without opening NovaAgent.
5. Lock the phone for 10 minutes, unlock, open YouTube, tap the bubble and speak: the microphone still works and a reply is spoken. If Android blocks the microphone from the background, stop and report it; do not add a workaround.

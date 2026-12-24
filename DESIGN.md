---
name: NovaAgent
description: A private assistant on your device. Calm, light, and it asks first.
colors:
  ground: "#f3f6ff"
  blob-blue: "rgba(96,165,250,0.55)"
  blob-pink: "rgba(244,114,182,0.4)"
  blob-peach: "rgba(253,186,116,0.45)"
  blob-mint: "rgba(110,231,183,0.4)"
  ink: "#0f172a"
  ink-2: "#334155"
  muted: "#4a5572"
  faint: "#6f7b9c"
  indigo: "#3e63dd"
  indigo-deep: "#3358d4"
  indigo-text: "#3a5bc7"
  indigo-tint: "rgba(62,99,221,0.1)"
  selected: "#e8edff"
  surface: "#ffffff"
  glass-top: "rgba(255,255,255,0.62)"
  glass-bottom: "rgba(255,255,255,0.3)"
  glass-edge: "rgba(255,255,255,0.65)"
  lite: "rgba(255,255,255,0.55)"
  lite-edge: "rgba(255,255,255,0.8)"
  user-bubble: "rgba(255,255,255,0.75)"
  line: "rgba(15,23,42,0.08)"
  line-strong: "rgba(15,23,42,0.14)"
  switch-off: "#c5cde3"
  scrim: "rgba(15,23,42,0.28)"
  success: "#18794e"
  success-tint: "rgba(48,164,108,0.12)"
  warning: "#ab6400"
  warning-tint: "rgba(255,186,24,0.16)"
  danger: "#ce2c31"
  danger-tint: "rgba(229,72,77,0.1)"
typography:
  display:
    fontFamily: "Plus Jakarta Sans, system-ui, sans-serif"
    fontSize: "40px"
    fontWeight: 600
    lineHeight: "48px"
    letterSpacing: "-1px"
  headline:
    fontFamily: "Plus Jakarta Sans, system-ui, sans-serif"
    fontSize: "30px"
    fontWeight: 600
    lineHeight: "38px"
    letterSpacing: "-0.7px"
  title-lg:
    fontFamily: "Plus Jakarta Sans, system-ui, sans-serif"
    fontSize: "20px"
    fontWeight: 600
    lineHeight: "28px"
    letterSpacing: "-0.2px"
  title:
    fontFamily: "Plus Jakarta Sans, system-ui, sans-serif"
    fontSize: "16px"
    fontWeight: 600
    lineHeight: "24px"
  body-lg:
    fontFamily: "Plus Jakarta Sans, system-ui, sans-serif"
    fontSize: "16px"
    fontWeight: 400
    lineHeight: "24px"
  body:
    fontFamily: "Plus Jakarta Sans, system-ui, sans-serif"
    fontSize: "15px"
    fontWeight: 400
    lineHeight: "24px"
  label:
    fontFamily: "Plus Jakarta Sans, system-ui, sans-serif"
    fontSize: "14px"
    fontWeight: 600
    lineHeight: "20px"
  caption:
    fontFamily: "Plus Jakarta Sans, system-ui, sans-serif"
    fontSize: "13px"
    fontWeight: 400
    lineHeight: "18px"
  overline:
    fontFamily: "Plus Jakarta Sans, system-ui, sans-serif"
    fontSize: "12px"
    fontWeight: 500
    lineHeight: "16px"
  data:
    fontFamily: "Geist Mono, ui-monospace, monospace"
    fontSize: "13px"
    fontWeight: 400
    lineHeight: "18px"
    fontFeature: "\"tnum\" 1"
rounded:
  sm: "12px"
  md: "16px"
  lg: "20px"
  xl: "28px"
  pill: "9999px"
spacing:
  "1": "4px"
  "2": "8px"
  "3": "12px"
  "4": "16px"
  "5": "20px"
  "6": "24px"
  "8": "32px"
  "12": "48px"
components:
  button-filled:
    backgroundColor: "{colors.indigo}"
    textColor: "{colors.surface}"
    typography: "{typography.label}"
    rounded: "{rounded.pill}"
    padding: "0 20px"
    height: "48px"
  button-filled-hover:
    backgroundColor: "{colors.indigo-deep}"
  button-tonal:
    backgroundColor: "{colors.indigo-tint}"
    textColor: "{colors.indigo-text}"
    typography: "{typography.label}"
    rounded: "{rounded.pill}"
    padding: "0 20px"
    height: "48px"
  button-outlined:
    backgroundColor: "{colors.lite-edge}"
    textColor: "{colors.ink}"
    typography: "{typography.label}"
    rounded: "{rounded.pill}"
    padding: "0 20px"
    height: "48px"
  button-danger:
    backgroundColor: "{colors.danger}"
    textColor: "{colors.surface}"
    typography: "{typography.label}"
    rounded: "{rounded.pill}"
    padding: "0 20px"
    height: "48px"
  button-dark:
    backgroundColor: "{colors.ink}"
    textColor: "{colors.surface}"
    typography: "{typography.label}"
    rounded: "{rounded.pill}"
    padding: "0 20px"
    height: "48px"
  icon-button:
    textColor: "{colors.ink-2}"
    rounded: "{rounded.pill}"
    size: "48px"
  icon-button-accent:
    backgroundColor: "{colors.indigo}"
    textColor: "{colors.surface}"
    rounded: "{rounded.pill}"
    size: "48px"
  chip:
    backgroundColor: "{colors.lite}"
    textColor: "{colors.ink}"
    typography: "{typography.label}"
    rounded: "{rounded.pill}"
    padding: "0 16px"
    height: "48px"
  chip-selected:
    backgroundColor: "{colors.selected}"
  card-lite:
    backgroundColor: "{colors.lite}"
    rounded: "{rounded.lg}"
    padding: "16px"
  composer:
    backgroundColor: "{colors.glass-top}"
    textColor: "{colors.ink}"
    typography: "{typography.body-lg}"
    rounded: "{rounded.xl}"
    padding: "14px 10px 10px 18px"
  message-user:
    backgroundColor: "{colors.user-bubble}"
    textColor: "{colors.ink}"
    typography: "{typography.body}"
    rounded: "{rounded.lg}"
    padding: "10px 16px"
  input:
    backgroundColor: "{colors.surface}"
    textColor: "{colors.ink}"
    typography: "{typography.body-lg}"
    rounded: "{rounded.md}"
    padding: "0 16px"
    height: "48px"
  nav-item-current:
    backgroundColor: "{colors.selected}"
    textColor: "{colors.ink}"
    typography: "{typography.label}"
    rounded: "{rounded.pill}"
    height: "44px"
  switch-on:
    backgroundColor: "{colors.indigo}"
    rounded: "{rounded.pill}"
    width: "52px"
    height: "32px"
  switch-off:
    backgroundColor: "{colors.switch-off}"
    rounded: "{rounded.pill}"
    width: "52px"
    height: "32px"
---

# Design System: NovaAgent

The design source is the Claude Design canvas "NovaAgent redesign" and its installed design system "NovaAgent design system". Its look is taken from prajanova.com: the same background blobs, glass panels, indigo accent and type. The old Stitch screens in `designs/` are not the reference any more (owner decision, 2026-12-24).

## Overview

**Creative North Star: "Morning Glass"**

NovaAgent should feel like a calm, bright room at the start of the day. Soft daylight colour pools in the corners of every screen (blue, pink, peach, mint), and the few things that float over it, such as the place you type, a sheet or the sidebar, are panes of frosted glass. Everything else sits quietly on the page: plain text for the assistant's replies, light cards for lists, and one indigo for the action that matters.

The assistant is honest and small. The design never shouts, never celebrates, and never hides what it is doing: steps tick as they run, confirm cards show exactly what will be sent, and lines like "Runs on this device" say plainly where data goes. Familiar patterns from Gemini and Claude-style chat apps carry the structure: a big greeting, the composer at the bottom, replies without bubbles. Brand shows through colour, glass and type, not new controls.

Rejected: dark themes picked by category, neon or purple gradients, gradient text, glass as decoration on content, emoji or Unicode icons, badges and eyebrows used as ornament, card grids as page structure, mono type as a "tech" costume, and anything that looks like the old dark teal Stitch screens.

**Key Characteristics:**
- Light ground with four corner blobs; content reads ink on white glass.
- Glass only on layers that float; lite cards for content in the flow.
- One indigo, kept for the primary action, the current selection, focus and the logo.
- Plus Jakarta Sans everywhere; Geist Mono only for data.
- Pills for everything you press, 48px tall.
- The same screen works at desktop and phone width; the sidebar becomes a drawer under 860px.

## Colors

A restrained palette: pale blue ground, navy ink, one indigo accent, and status colours only for outcomes.

### Primary
- **Nova Indigo** (#3e63dd): the primary action on a screen (Send once, Get started, Download), the Talk button, switches when on, the current selection's check, focus rings and the logo. Hover and press go to **Deep Indigo** (#3358d4). As text on light glass use **Indigo Ink** (#3a5bc7), and as a tonal fill **Indigo Wash** (rgba(62,99,221,0.1)).

### Neutral
- **Morning Ground** (#f3f6ff): the page under the blobs.
- **Daylight Blobs**: Sky (rgba(96,165,250,0.55)) top left, Blush (rgba(244,114,182,0.4)) top right, Apricot (rgba(253,186,116,0.45)) bottom right, Mint (rgba(110,231,183,0.4)) bottom left. Each is a radial gradient about 60% × 45% of the screen, fading out at 62%.
- **Night Ink** (#0f172a): text, icons, and the dark End and Stop buttons. **Slate** (#334155) for icons and secondary controls.
- **Muted** (#4a5572): descriptions, captions, section titles. **Faint** (#6f7b9c): text of 24px and up only, such as the grey second line of the greeting.
- **Glass** (rgba(255,255,255,0.62) to rgba(255,255,255,0.3), edge rgba(255,255,255,0.65)), **Lite** (rgba(255,255,255,0.55), edge rgba(255,255,255,0.8)), **Selected** (#e8edff), **Lines** (rgba(15,23,42,0.08); stronger rgba(15,23,42,0.14) for outlines).

### Status
- **Done** (#18794e on rgba(48,164,108,0.12)), **Waiting** (#ab6400 on rgba(255,186,24,0.16)), **Stopped or destructive** (#ce2c31 on rgba(229,72,77,0.1)). Status colours mark outcomes and warnings only, never decoration.

### Named Rules
**The One Indigo Rule.** A screen has one filled indigo button. A second action is tonal, outlined or text.

**The Daylight Contrast Rule.** Body text over the ground or glass is Night Ink or Muted (4.5:1 or more). Faint is for 24px text and larger, and nothing important sits on the strongest part of a blob.

## Typography

**Display, body and label font:** Plus Jakarta Sans (Google Fonts), falling back to system-ui. It is friendly and round without being soft, and carries everything from the greeting to button labels.
**Data font:** Geist Mono (Google Fonts) with tabular numbers, only for times, sizes, file names and reply stats.

The scale is fixed (no fluid sizes) with tight steps, as a product UI should have.

### Hierarchy
- **Display** (600, 40/48px, -1px): the Home greeting and the Talk transcript. One per screen.
- **Headline** (600, 30/38px, -0.7px): top-level screen titles (Settings, Scheduled rules).
- **Title large** (600, 20/28px, -0.2px): sheet and dialog titles.
- **Title** (600, 16/24px): card and row titles.
- **Body large** (400, 16/24px): the composer and message drafts in confirm cards.
- **Body** (400, 15/24px): chat messages and descriptions; keep prose to about 70 characters a line.
- **Label** (600, 14/20px): buttons, chips, nav items.
- **Caption** (400, 13/18px): row descriptions, step lines, notes.
- **Overline** (500, 12/16px): footnotes only. Nothing is smaller than 12px.
- **Data** (Geist Mono 400, 13/18px): "10:00", "1.0 GB", "rent-december.pdf", "48 tokens · 21 tok/s · 2.3 s".

On Android, map these roles onto the Material 3 type scale in `NovaDesign.kt` (`NovaType`) in sp, so text follows the system font size.

## Layout

- **Breakpoint:** 860px. Wider shows a fixed 280px glass sidebar on the left; narrower hides it behind a menu button and opens the same content as a drawer.
- **Columns:** chat and Home content centred at most 760px wide; lists and settings at most 640px. Settings on desktop splits into a 200px section list and a detail pane, 40px apart.
- **Full-screen moments** with no sidebar: Welcome, Choose a model (480–520px column), Talk.
- **Spacing rhythm:** 4px steps (4, 8, 12, 16, 20, 24, 32, 48). Phone gutter 20px; 22px between chat messages; 12px between cards; 28–32px above a new section.
- **Composer** stays at the bottom, 12px from the sides and 20px from the bottom edge, inside the same 760px column.
- **Touch:** every target is at least 48px, with 8px between neighbours.

## Elevation & Depth

Layered glass. The page is flat: content and lite cards carry no shadow. Only layers that float above the content get glass and a soft navy shadow, and things that float over another app get a stronger, neutral one.

**Shadow Vocabulary:**
- **Glass** (`inset 0 1px rgba(255,255,255,0.95), 0 12px 40px rgba(30,58,138,0.14)`, with `backdrop-filter: blur(24px) saturate(180%)`): the composer, the desktop sidebar, sheets and dialogs, the Variant B sheet.
- **Float** (`0 12px 40px rgba(15,23,42,0.18)`): the voice bubble's cards and the screen-control bar over other apps, snackbars.
- **Knob** (`0 1px 3px rgba(15,23,42,0.2)`): switch knobs and the selected segment.
- **Scrim** (rgba(15,23,42,0.28)): behind a drawer, sheet or dialog.

**The Glass Floats Rule.** If it scrolls with the content, it is not glass. Glass means "this sits above the page".

## Shapes

Round and soft, never sharp. Everything you press is a pill (9999px): buttons, chips, switches, segmented controls, tags. Cards and message bubbles use 20px corners, list rows 16px, small inner surfaces such as a draft inside a card 12px, and glass panels 28px. On a phone a sheet keeps 28px top corners and sits flush with the bottom. Borders are 1px and light (white edges on glass, rgba(15,23,42,0.08) dividers inside cards). No one-sided borders or accent bars.

## Components

Each component has a live preview and guidelines in the "NovaAgent design system" artifact, and classes in its `components/bundle.css` (`.nv-*`).

- **Buttons:** pill, 48px tall, label type. *Filled* indigo is the one primary action; *tonal* is the softer second action and always "Always allow"; *outlined* is the safe way out (No, Cancel, Keep it); *text* for small in-row actions (Change, Remove); *danger* replaces filled only when something is deleted; *dark* ends or stops something running (End, Stop). Hover deepens the fill; focus shows a 2px indigo ring 2px out; disabled drops to rgba(15,23,42,0.06) with 38% ink; loading keeps the width and shows a spinner with the action ("Connecting…").
- **Icon buttons:** 48px circles with one 20–22px line icon and an `aria-label`. Indigo only for Talk.
- **Chips:** 48px pills on lite glass. Suggestion chips above the composer scroll sideways; filter chips use the Selected fill when pressed.
- **Composer (signature):** the glass panel at the bottom of Home and every chat. Home shows the tall form (+, Tools, dictate, Talk); a chat shows one line; while a turn runs it reads "Working…" with a dark Stop button.
- **Messages:** the person's messages are white-glass bubbles on the right; NovaAgent's replies are plain text beside the logo. Each tool it ran is one caption line with a green check. On-device replies end with reply stats in Data type.
- **Confirm card (signature):** a lite card naming the action and its target, showing exactly what will be sent, with **No** (outlined), **[verb] once** (filled) and **Always allow …** (tonal) under it; a spoken yes or no counts the same, with no line on the card saying so. Deleting uses danger and never offers Always allow.
- **Step list:** done steps muted with a green check, the running step in ink with a spinner, later steps with an empty ring, then one honest line about the wait.
- **Lists and settings:** rows at least 56px (64px with a description), title in 15px medium, description in caption, control at the end. Groups of rows share one lite card with dividers.
- **Inputs:** label above, hint below, 48px tall, 16px corners, rgba(15,23,42,0.14) border; focus adds the indigo ring; errors turn the border and hint danger red and say what to do next.
- **Navigation:** the sidebar (desktop) and drawer (phone) hold New chat (filled), Talk, Scheduled rules, Memory, Activity, Recent chats and Settings; the current item uses Selected and `aria-current`.
- **Sheets:** short, self-contained choices (model for this chat, add to chat, chat options). Bottom sheet with a drag handle on a phone, centred 440px dialog on desktop.
- **Voice bubble (signature):** a 64px button over other apps: white with the logo when idle, indigo with voice bars when listening or speaking, white with a spinner when working. Its cards rise above it in float shadow.
- **Feedback:** tags for outcomes (Done, Waiting, Stopped); a dark snackbar with at most one action (Undo); empty states with one tinted icon, what will appear and the exact words to say, and one tonal button; a progress bar with real numbers in Data type.

## Do's and Don'ts

### Do:
- **Do** put the four blobs on every screen's ground (#f3f6ff), sized to the screen.
- **Do** keep glass to the composer, sidebar, sheets, dialogs and bubble cards.
- **Do** make every touch target at least 48px, and keep 8px between neighbours.
- **Do** use one filled indigo (#3e63dd) button per screen or card.
- **Do** show a confirm card with No, once and Always allow for every ask-first action.
- **Do** say plainly where data goes ("Runs on this device. Nothing leaves it.") and be honest about waits.
- **Do** label sample content "Example" in designs, and leave unknown facts as [PLACEHOLDER].
- **Do** stop spinners and voice bars when Reduce Motion is on; keep state changes to 150–250ms ease-out.

### Don't:
- **Don't** use a dark theme, neon, purple gradients or gradient text.
- **Don't** put glass or blur on content that scrolls with the page, or a card inside a card.
- **Don't** use Geist Mono for anything but data.
- **Don't** set text under 12px, or Faint (#6f7b9c) under 24px.
- **Don't** use emoji or Unicode symbols as icons; use 1.8px line icons.
- **Don't** add eyebrows above headings, decorative badges, one-sided accent borders, or same-size icon card grids as page structure.
- **Don't** show ads, "Upgrade" buttons, other companies' logos, or the old name "Draco".

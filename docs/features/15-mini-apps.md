# Feature 15: Mini apps built in chat

Status: idea, copied from Mika (2026-12-16).
Reference: Mika (`wangzan101/Mika`, Apache-2.0 per its README). Read from its README and `docs/dev/architecture.md` on 2026-12-16; **not verified against its source code**, so check the real code before copying anything. Mika is built for large cloud models and Chinese apps; Draco runs a 2B model with a 2,048-token window, so everything here is the lightweight version.

## Summary
"Make me a habit tracker / expense list / shopping list": a tiny data-backed tool the user creates by describing it, kept in the launcher.

## Mika reference
Mini apps are small data-backed tools with `miniapp_*` tools; their content is treated as untrusted.

## Design
- A mini app is a schema (fields), a list view and a few verbs (`add`, `list`, `delete`, `sum`) stored in Room with a name. No generated code: the model only fills the schema.
- Tools: `miniapp_create(name, fields)` (confirm), `miniapp_add`, `miniapp_query`.
- Shown as a card or a home-screen widget later.

## Prerequisites
Memory (07) shares the storage. Low priority; a notes-plus feature.

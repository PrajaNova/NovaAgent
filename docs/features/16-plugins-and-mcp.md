# Feature 16: Plugins and MCP

Status: idea, copied from Mika (2026-12-16).
Reference: Mika (`wangzan101/Mika`, Apache-2.0 per its README). Read from its README and `docs/dev/architecture.md` on 2026-12-16; **not verified against its source code**, so check the real code before copying anything. Mika is built for large cloud models and Chinese apps; Draco runs a 2B model with a 2,048-token window, so everything here is the lightweight version.

## Summary
Let outside code add tools and skills, and let other agents use Draco's tools.

## Mika reference
`PluginInstaller` / `PluginManifest`: a plugin declares skills, shell-script tools named `plugin_<id>_<tool>` and a prompt transform; only `run-scripts` and `rewrite-prompt` permissions exist. Mika is an MCP server (for desktop agents) and an MCP client.

## Design (later)
- Start with **skill packs** only (04): a zip of `SKILL.md` files, no code, installed from a file.
- MCP client for read-only remote tools once there is a clear use; MCP server to expose `find_files` and notes to a desktop agent over the network is a privacy decision for the owner.
- No shell-script plugins: they run outside any sandbox.

## Prerequisites
Skills (04). Not before the core features are stable.

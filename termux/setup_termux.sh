#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

echo "1/4 Updating Termux packages..."
export DEBIAN_FRONTEND=noninteractive
pkg update -y
pkg install -y curl python termux-api ripgrep fd poppler jq -o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold"

if [ ! -d "$HOME/storage/shared" ]; then
    echo "2/4 Requesting shared storage access (grant permission on the Android prompt)..."
    termux-setup-storage || true
else
    echo "2/4 Shared storage already linked at ~/storage/shared."
fi

if ! command -v agy >/dev/null 2>&1 && [ ! -x "$HOME/.local/bin/agy" ]; then
    echo "3/4 Installing Antigravity CLI (agy)..."
    curl -fsSL https://antigravity.google/cli/install.sh | bash
else
    echo "3/4 Antigravity CLI already installed."
fi

echo "4/4 Installing phone-agent skill, Draco relay, and Termux settings..."
mkdir -p "$HOME/.gemini/skills/phone-agent" "$HOME/.local/bin" "$HOME/.termux"
cp "$SCRIPT_DIR/phone-agent-SKILL.md" "$HOME/.gemini/skills/phone-agent/SKILL.md"
cp "$SCRIPT_DIR/draco_relay.py" "$HOME/.local/bin/draco-relay"
chmod +x "$HOME/.local/bin/draco-relay"
# Android has no /usr/bin/env; RUN_COMMAND (used by Draco) runs without termux-exec, so pin the shebang.
termux-fix-shebang "$HOME/.local/bin/draco-relay"
grep -q '.local/bin' "$HOME/.bashrc" 2>/dev/null || echo 'export PATH="$HOME/.local/bin:$PATH"' >> "$HOME/.bashrc"
rm -f "$HOME/.local/bin/draco-agy-bridge"

TERMUX_PROPS="$HOME/.termux/termux.properties"
touch "$TERMUX_PROPS"
if ! grep -qE '^[[:space:]]*allow-external-apps[[:space:]]*=[[:space:]]*true[[:space:]]*(#.*)?$' "$TERMUX_PROPS"; then
    grep -vE '^[[:space:]]*#?[[:space:]]*allow-external-apps[[:space:]]*=' "$TERMUX_PROPS" > "$TERMUX_PROPS.tmp" || true
    if [ -s "$TERMUX_PROPS.tmp" ] && [ -n "$(tail -c 1 "$TERMUX_PROPS.tmp")" ]; then
        printf '\n' >> "$TERMUX_PROPS.tmp"
    fi
    printf 'allow-external-apps=true\n' >> "$TERMUX_PROPS.tmp"
    mv "$TERMUX_PROPS.tmp" "$TERMUX_PROPS"
fi

if command -v termux-reload-settings >/dev/null 2>&1; then
    termux-reload-settings || true
fi

echo ""
echo "Done! Next steps:"
echo "  1. Sign in once:  ~/.local/bin/agy login"
echo "  2. In Draco Launcher -> Settings -> Agent setup, check that all items are green."
echo "     (Draco starts ~/.local/bin/draco-relay automatically when needed.)"
echo "  The relay keeps the phone awake (termux-wake-lock) only while agy is replying,"
echo "  so it uses no extra battery when idle. Its log is ~/.draco-relay.log."

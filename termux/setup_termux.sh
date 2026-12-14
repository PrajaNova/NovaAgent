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

echo "4/4 Installing phone-agent skill and bridge..."
mkdir -p "$HOME/.gemini/skills/phone-agent" "$HOME/.local/bin"
cp "$SCRIPT_DIR/phone-agent-SKILL.md" "$HOME/.gemini/skills/phone-agent/SKILL.md"
cp "$SCRIPT_DIR/agy_bridge.py" "$HOME/.local/bin/draco-agy-bridge"
chmod +x "$HOME/.local/bin/draco-agy-bridge"

echo ""
echo "Done! Next steps:"
echo "  1. Sign in once:  ~/.local/bin/agy login"
echo "  2. Start bridge:  termux-wake-lock && ~/.local/bin/draco-agy-bridge"
echo "  3. In Draco Launcher Settings -> AI Backend -> select 'Antigravity (Termux)'."

#!/usr/bin/env bash
# Install TUA on Raspberry Pi OS or another Debian-family system.
#   sudo ./install/install.sh
#   ./install/install.sh --user
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
MODE="system"
if [[ "${1:-}" == "--user" ]]; then
  MODE="user"
fi

if [[ "$MODE" == "system" ]]; then
  if [[ "$(id -u)" -ne 0 ]]; then
    echo "Run sudo ./install/install.sh, or ./install/install.sh --user to install into your home directory." >&2
    exit 1
  fi
  PREFIX="${RUTKEEPER_PREFIX:-/opt/rutkeeper}"
  DATA="${RUTKEEPER_DATA_DIR:-/var/lib/rutkeeper}"
  if command -v apt-get >/dev/null 2>&1; then
    apt-get update
    apt-get install -y python3 python3-venv ca-certificates
  fi
else
  PREFIX="${RUTKEEPER_PREFIX:-$HOME/.local/rutkeeper}"
  DATA="${RUTKEEPER_DATA_DIR:-$HOME/.local/share/rutkeeper}"
fi

mkdir -p "$PREFIX" "$DATA/backups"
if [[ -d /boot/firmware ]]; then
  FILE_ROOT="/boot/firmware"
else
  FILE_ROOT="$DATA"
fi
mkdir -p "$FILE_ROOT/Firmware" "$FILE_ROOT/Config 1" "$FILE_ROOT/Config 2" "$FILE_ROOT/api"
chmod 0775 "$FILE_ROOT/Firmware" "$FILE_ROOT/Config 1" "$FILE_ROOT/Config 2" "$FILE_ROOT/api" || true
if [[ "$MODE" == "system" ]] && command -v systemctl >/dev/null 2>&1; then
  systemctl stop rutkeeper.service 2>/dev/null || true
fi
rm -rf "$PREFIX/rutkeeper"
cp -a "$ROOT/rutkeeper" "$PREFIX/rutkeeper"
cp "$ROOT/requirements.txt" "$PREFIX/requirements.txt"

if [[ ! -x "$PREFIX/.venv/bin/python" ]]; then
  python3 -m venv "$PREFIX/.venv"
fi
"$PREFIX/.venv/bin/pip" install --upgrade pip
"$PREFIX/.venv/bin/pip" install -r "$PREFIX/requirements.txt"

if [[ "$MODE" == "system" ]]; then
  if ! id rutkeeper >/dev/null 2>&1; then
    useradd --system --home-dir "$DATA" --shell /usr/sbin/nologin rutkeeper
  fi
  chown -R rutkeeper:rutkeeper "$PREFIX" "$DATA"
  cat > /etc/systemd/system/rutkeeper.service <<EOF
[Unit]
Description=TUA Teltonika firmware and config keeper
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=rutkeeper
Group=rutkeeper
WorkingDirectory=$PREFIX
Environment=RUTKEEPER_DATA=$DATA
Environment=RUTKEEPER_FILES=$FILE_ROOT
Environment=RUTKEEPER_HOST=0.0.0.0
Environment=RUTKEEPER_PORT=8741
Environment=RUTKEEPER_TLS=1
Environment=PYTHONDONTWRITEBYTECODE=1
ExecStart=$PREFIX/.venv/bin/python -m rutkeeper
Restart=on-failure
RestartSec=3
NoNewPrivileges=true
ProtectSystem=strict
ProtectHome=true
PrivateTmp=true
ReadWritePaths=$DATA
UMask=0077

[Install]
WantedBy=multi-user.target
EOF
  cat > /usr/local/bin/tua-user <<EOF
#!/usr/bin/env bash
# Manage TUA dashboard accounts: tua-user add|passwd|remove --email ADDRESS, tua-user list, or tua-user import-partsync
set -euo pipefail
if [[ "\$(id -u)" -ne 0 ]]; then
  exec sudo "\$0" "\$@"
fi
cd "$PREFIX"
# Import runs as root so it can read PartSync's database under the Pi user's home.
if [[ "\${1:-}" == "import-partsync" ]]; then
  env RUTKEEPER_DATA="$DATA" "$PREFIX/.venv/bin/python" -m rutkeeper user import-partsync
  status=\$?
  chown rutkeeper:rutkeeper "$DATA"/rutkeeper.sqlite* 2>/dev/null || true
  exit \$status
fi
exec runuser -u rutkeeper -- env RUTKEEPER_DATA="$DATA" "$PREFIX/.venv/bin/python" -m rutkeeper user "\$@"
EOF
  chmod 0755 /usr/local/bin/tua-user
  /usr/local/bin/tua-user import-partsync || true
  chown -R rutkeeper:rutkeeper "$DATA"
  systemctl daemon-reload
  systemctl enable --now rutkeeper.service
  PI_IP="$(hostname -I | awk '{print $1}')"
  echo
  echo "TUA is running at https://${PI_IP}:8741"
  echo "Accept the self-signed certificate once. Workbench and live label scan use that same address."
  echo "Phones on this Wi-Fi can use the TUA app. It connects to https://${PI_IP}:8741."
  if [[ -d /etc/avahi/services ]]; then
    cp "$ROOT/install/avahi/tua.service" /etc/avahi/services/tua.service
    systemctl try-reload-or-restart avahi-daemon.service || true
    echo "This Pi announces itself on the network so the phone can find it."
  fi
  echo "Data directory: $DATA"
  if /usr/local/bin/tua-user list | grep -q '@'; then
    echo "Sign in with the PartSync account copied from this Pi, or with an account already on TUA."
  elif [[ -t 0 ]]; then
    echo
    echo "The dashboard needs an account before anyone can sign in."
    echo "PartSync on this Pi had no account to copy."
    read -r -p "Email for the first account (blank to skip): " FIRST_EMAIL
    if [[ -n "$FIRST_EMAIL" ]]; then
      read -r -p "Name to show (optional): " FIRST_NAME
      /usr/local/bin/tua-user add --email "$FIRST_EMAIL" --name "$FIRST_NAME" || true
    fi
  fi
  echo "Manage accounts with: sudo tua-user add --email you@example.com --name \"Your name\""
  echo "Copy the PartSync account again with: sudo tua-user import-partsync"
else
  mkdir -p "$HOME/.local/bin"
  cat > "$HOME/.local/bin/tua-user" <<EOF
#!/usr/bin/env bash
# Manage TUA dashboard accounts: tua-user add|passwd|remove --email ADDRESS, tua-user list, or tua-user import-partsync
set -euo pipefail
cd "$PREFIX"
exec env RUTKEEPER_DATA="$DATA" "$PREFIX/.venv/bin/python" -m rutkeeper user "\$@"
EOF
  chmod 0755 "$HOME/.local/bin/tua-user"
  "$HOME/.local/bin/tua-user" import-partsync || true
  echo
  echo "Installed into $PREFIX"
  echo "Start it with:"
  echo "  RUTKEEPER_DATA=$DATA RUTKEEPER_HOST=0.0.0.0 RUTKEEPER_PORT=8741 RUTKEEPER_TLS=1 $PREFIX/.venv/bin/python -m rutkeeper"
  echo "Copy the PartSync account with:"
  echo "  $HOME/.local/bin/tua-user import-partsync"
  echo "Add the first account with:"
  echo "  $HOME/.local/bin/tua-user add --email you@example.com"
fi

echo "Keep this host off the public internet. It stores router admin passwords."

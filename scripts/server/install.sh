#!/usr/bin/env bash
# Boop VPN server installer: one command on a fresh Ubuntu 22.04 / 24.04 server (KVM), as root.
#
#   curl -fsSL https://raw.githubusercontent.com/ksenxxoen/JagaNet/claude/adoring-brown-s8fqex/scripts/server/install.sh | bash
#
# Installs and configures:
#   - AmneziaWG (the VPN, default protocol) with a fresh obfuscation profile
#     (falls back to plain WireGuard if the AmneziaWG kernel module can't be built)
#   - PostgreSQL (database)
#   - the Boop VPN backend, built from source, as a systemd service
#   - Caddy with a free HTTPS certificate on <ip>.sslip.io (no domain needed)
# Safe to run again: finished steps are skipped, the backend is rebuilt and restarted.
#
# Options (environment variables):
#   OWNER_EMAIL=you@example.com   gets the owner dashboard (default: owner@jaganet.dev)
#   JAGANET_DOMAIN=vpn.example.com  your own domain instead of <ip>.sslip.io (remembered for later
#                                 updates; its A record must point at this server, Cloudflare "DNS only")
#   JAGANET_BRANCH=...            git branch to deploy
#   Optional, written to /etc/jaganet/env when given (all can be changed later in the admin panel):
#   SMTP_HOST SMTP_PORT SMTP_USER SMTP_PASSWORD SMTP_FROM SMTP_SECURITY   outgoing e-mail
#   ALERT_EMAILS ALERT_TELEGRAM_CHAT_IDS   who gets server alerts
#   CHANNEL_MBPS HOST_TRAFFIC_LIMIT_GB     the internet channel's capacity and the hosting plan's monthly traffic
#   TELEGRAM_BOT_TOKEN=123:abc    turn on the Telegram bot (token from @BotFather), e.g.
#     curl -fsSL …/install.sh | TELEGRAM_BOT_TOKEN=123:abc bash
#   TELEGRAM_SUPPORT_CHAT_ID TELEGRAM_LOGIN_WIDGET TELEGRAM_MODE …   the bot's options (docs/WEB-AND-TELEGRAM.md)
set -euo pipefail

REPO="${JAGANET_REPO:-https://github.com/ksenxxoen/JagaNet.git}"
BRANCH="${JAGANET_BRANCH:-claude/adoring-brown-s8fqex}"
OWNER_EMAIL="${OWNER_EMAIL:-owner@jaganet.dev}"
APP_DIR=/opt/jaganet
ENV_FILE=/etc/jaganet/env
AWG_PORT=51821
WG_PORT=51820
SUBNET=10.8.0.0/24
NODE_ADDR=10.8.0.1/24

step() { printf '\n\033[1;32m==> %s\033[0m\n' "$*"; }
note() { printf '    %s\n' "$*"; }
fail() { printf '\n\033[1;31mxx %s\033[0m\n' "$*" >&2; exit 1; }
trap 'fail "Stopped at line $LINENO: $BASH_COMMAND"' ERR

[ "$(id -u)" = 0 ] || fail "Run this as root (log in as root, or prefix with sudo)."
. /etc/os-release
[ "${ID:-}" = ubuntu ] || fail "This installer supports Ubuntu 22.04 / 24.04 (found: ${PRETTY_NAME:-unknown})."
export DEBIAN_FRONTEND=noninteractive
# Some hosting images leave the hostname out of /etc/hosts; sudo then warns on every call.
getent hosts "$(hostname)" >/dev/null 2>&1 || echo "127.0.1.1 $(hostname)" >> /etc/hosts

PUBLIC_IP="$(curl -4 -fsS https://api.ipify.org || curl -4 -fsS https://ifconfig.me || true)"
[ -n "$PUBLIC_IP" ] || fail "Couldn't find this server's public IPv4 address."
SSLIP_HOST="${PUBLIC_IP//./-}.sslip.io"
# A domain given once is remembered (PUBLIC_URL); updates without JAGANET_DOMAIN keep it.
SAVED_DOMAIN="$(sed -n 's|^PUBLIC_URL=https://\([^/]*\)/*$|\1|p' "$ENV_FILE" 2>/dev/null | grep -vE '\.sslip\.io$' | head -1 || true)"
DOMAIN="${JAGANET_DOMAIN:-${SAVED_DOMAIN:-$SSLIP_HOST}}"
DOMAIN="$(printf '%s' "$DOMAIN" | tr 'A-Z' 'a-z' | sed 's|^https\?://||; s|/.*||')"
if [ "$DOMAIN" != "$SSLIP_HOST" ]; then
  # The domain must point straight at this server, or no certificate can be issued and every
  # link breaks. Cloudflare's orange cloud (proxy) hides the server's IP: it has to be grey.
  RESOLVED="$(getent ahostsv4 "$DOMAIN" 2>/dev/null | awk '{print $1; exit}')"
  [ "$RESOLVED" = "$PUBLIC_IP" ] || fail "$DOMAIN points to ${RESOLVED:-nothing}, not to this server ($PUBLIC_IP).
  Add a DNS record: type A, name @ (the domain itself), value $PUBLIC_IP.
  In Cloudflare set Proxy status to \"DNS only\" (grey cloud). Wait a minute, then run this again."
fi
WAN_IF="$(ip -4 route show default | awk '{print $5; exit}')"
# City and country for the app's "Server location" (best effort).
LOCATION="$(curl -fsS "https://ipinfo.io/$PUBLIC_IP/json" 2>/dev/null | python3 -c '
import json, sys
try:
    d = json.load(sys.stdin); print((d.get("city") or "Server") + "|" + (d.get("country") or "XX"))
except Exception:
    print("Server|XX")' 2>/dev/null || echo "Server|XX")"
CITY="${LOCATION%%|*}"
COUNTRY="${LOCATION##*|}"
note "Server: $PUBLIC_IP ($CITY, $COUNTRY)  ·  address: https://$DOMAIN  ·  network interface: $WAN_IF"

# ------------------------------------------------------------------ packages
step "Installing system packages (a few minutes)"
# The old Caddy repository (cloudsmith) now answers "402 Payment Required" and breaks
# apt-get update; Caddy comes from Ubuntu itself now.
for f in $(grep -lr "dl.cloudsmith.io/public/caddy" /etc/apt/sources.list.d 2>/dev/null); do rm -f "$f"; done
rm -f /usr/share/keyrings/caddy-stable-archive-keyring.gpg
apt-get update -q
apt-get install -y -q ca-certificates curl git gnupg iptables python3 software-properties-common sudo iputils-ping \
  postgresql openjdk-21-jdk-headless "linux-headers-$(uname -r)" >/dev/null || \
apt-get install -y -q ca-certificates curl git gnupg iptables python3 software-properties-common sudo \
  postgresql openjdk-21-jdk-headless >/dev/null

# ------------------------------------------------------------------ VPN
step "Installing the VPN (AmneziaWG 3.1)"
PROTOCOL=amneziawg
# AmneziaWG 3.1 (a first packet that looks like DNS, encrypted headers, random trailers) is
# what gets through mobile networks that cut older AmneziaWG after the first handshake. It needs
# current amneziawg-tools and amneziawg-go, built from source: the same userspace VPN the
# AmneziaVPN app runs on the servers it installs. The PPA kernel module lags behind, so it is
# switched off (earlier versions of this installer used it).
GO_DIR=/opt/jaganet/go
AWG_STAMP=/opt/jaganet/awg-userspace.txt
AWG_V3=""
# The AmneziaWG release this installer runs. Running it again on a server with an older build
# updates it (the VPN restarts for a few seconds). Newer releases: update these two lines.
AWG_GO_REF=v3.1.20260828
AWG_TOOLS_REF=v3.1.20260812
awg_current() { [ -f "$AWG_STAMP" ] && grep -q "amneziawg-go $AWG_GO_REF " "$AWG_STAMP" && grep -q "amneziawg-tools $AWG_TOOLS_REF " "$AWG_STAMP"; }
build_awg_userspace() { # builds in a temp dir; installs only if everything built
  apt-get install -y -q build-essential >/dev/null || return 1
  case "$(uname -m)" in x86_64) GOARCH=amd64 ;; aarch64) GOARCH=arm64 ;; *) return 1 ;; esac
  local b; b="$(mktemp -d)"
  git clone -q --depth 1 --branch "$AWG_TOOLS_REF" https://github.com/amnezia-vpn/amneziawg-tools.git "$b/tools" || return 1
  git clone -q --depth 1 --branch "$AWG_GO_REF" https://github.com/amnezia-vpn/amneziawg-go.git "$b/go" || return 1
  # Go: at least what amneziawg-go asks for; an older one from an earlier run is replaced.
  local need have
  need="go$(awk '/^go /{print $2; exit}' "$b/go/go.mod")"
  have="$("$GO_DIR/bin/go" env GOVERSION 2>/dev/null || true)"
  if [ -z "$have" ] || [ "$(printf '%s\n%s\n' "$need" "$have" | sort -V | head -1)" != "$need" ]; then
    GOVER="$(curl -fsS 'https://go.dev/VERSION?m=text' | head -1)" || return 1
    rm -rf "$GO_DIR" && mkdir -p "$GO_DIR"
    curl -fsSL "https://dl.google.com/go/$GOVER.linux-$GOARCH.tar.gz" | tar -xz -C "$GO_DIR" --strip-components=1 || return 1
  fi
  make -s -C "$b/tools/src" >/dev/null || return 1
  ( cd "$b/go" && PATH="$GO_DIR/bin:$PATH" GOTOOLCHAIN=local go build -o "$b/amneziawg-go" . ) || return 1
  # Built: now replace the distro packages (their awg would shadow ours) and install.
  apt-get remove -y -q amneziawg amneziawg-dkms amneziawg-tools >/dev/null 2>&1 || true
  make -s -C "$b/tools/src" install WITH_WGQUICK=yes WITH_SYSTEMDUNITS=yes >/dev/null || return 1
  install -m 755 "$b/amneziawg-go" /usr/bin/amneziawg-go
  systemctl daemon-reload
  echo "amneziawg-tools $AWG_TOOLS_REF ($(git -C "$b/tools" rev-parse --short HEAD)), amneziawg-go $AWG_GO_REF ($(git -C "$b/go" rev-parse --short HEAD)), built $(date -u +%F)" > "$AWG_STAMP"
  rm -rf "$b"
}
if [ -c /dev/net/tun ]; then
  if ! awg_current || [ -n "${AWG_REBUILD:-}" ] || ! command -v amneziawg-go >/dev/null 2>&1 || ! command -v awg-quick >/dev/null 2>&1; then
    note "Building AmneziaWG from source (a few minutes)."
    build_awg_userspace || note "Couldn't build AmneziaWG 3.1 here."
  fi
  if [ -f "$AWG_STAMP" ] && command -v amneziawg-go >/dev/null 2>&1 && command -v awg-quick >/dev/null 2>&1; then
    AWG_V3=1
    # Never let awg-quick pick the (older) kernel module again.
    printf 'install amneziawg /bin/false\n' > /etc/modprobe.d/jaganet-amneziawg.conf
    note "AmneziaWG 3.1: $(cat "$AWG_STAMP")"
  fi
fi
if [ -z "$AWG_V3" ] && ! [ -f /etc/amnezia/amneziawg/awg0.conf ]; then
  PROTOCOL=wireguard
  note "AmneziaWG couldn't be installed on this server; using plain WireGuard instead."
  note "(The apps fall back to it automatically.)"
  apt-get install -y -q wireguard-tools >/dev/null
  modprobe wireguard
elif [ -z "$AWG_V3" ]; then
  note "Keeping the AmneziaWG version that is already installed."
fi

# IP forwarding, so VPN clients reach the internet.
echo 'net.ipv4.ip_forward=1' > /etc/sysctl.d/90-jaganet.conf
sysctl -q -p /etc/sysctl.d/90-jaganet.conf

# ------------------------------------------------------------------ build the backend
step "Building the Boop VPN backend (first time: 5-10 minutes)"
# Small servers (1-2 GB RAM) need swap for the build.
MEM_MB=$(awk '/MemTotal/ {print int($2/1024)}' /proc/meminfo)
SWAP_MB=$(awk '/SwapTotal/ {print int($2/1024)}' /proc/meminfo)
if [ $((MEM_MB + SWAP_MB)) -lt 3500 ] && [ ! -f /swapfile ]; then
  note "Adding 2 GB swap (this server has ${MEM_MB} MB RAM)."
  { fallocate -l 2G /swapfile 2>/dev/null || dd if=/dev/zero of=/swapfile bs=1M count=2048 status=none; } \
    && chmod 600 /swapfile && mkswap /swapfile >/dev/null && swapon /swapfile \
    && echo '/swapfile none swap sw 0 0' >> /etc/fstab || note "(couldn't add swap; continuing)"
fi
mkdir -p "$APP_DIR"
if [ -d "$APP_DIR/src/.git" ]; then
  git -C "$APP_DIR/src" fetch -q --depth 1 origin "$BRANCH"
  git -C "$APP_DIR/src" reset -q --hard FETCH_HEAD
else
  git clone -q --depth 1 --branch "$BRANCH" "$REPO" "$APP_DIR/src" || \
    fail "Couldn't download the code from $REPO. If the repository is private, make it public or clone it to $APP_DIR/src yourself, then run this again."
fi
( cd "$APP_DIR/src" && JAGANET_SERVER_ONLY=1 ./gradlew -q --no-daemon \
    -Dorg.gradle.jvmargs="-Xmx1g -Dfile.encoding=UTF-8" -Pkotlin.compiler.execution.strategy=in-process \
    :server:installDist )
rm -rf "$APP_DIR/server.new" && cp -r "$APP_DIR/src/server/build/install/server" "$APP_DIR/server.new"
rm -rf "$APP_DIR/server" && mv "$APP_DIR/server.new" "$APP_DIR/server"
note "Commit $(git -C "$APP_DIR/src" rev-parse --short HEAD) built."

# ------------------------------------------------------------------ VPN interface
step "Configuring the VPN interface"
if [ "$PROTOCOL" = amneziawg ]; then
  CONF_DIR=/etc/amnezia/amneziawg; IFACE=awg0; TOOL=awg
else
  CONF_DIR=/etc/wireguard; IFACE=wg0; TOOL=wg
fi
CONF="$CONF_DIR/$IFACE.conf"
# The full AmneziaWG profile, client-only keys (I1…) included; the server's file leaves those out.
PROFILE="$CONF_DIR/$IFACE.profile.json"
mkdir -p "$CONF_DIR" && chmod 700 "$CONF_DIR"
JAVA_CP="$APP_DIR/server/lib/*"
NEW_PROFILE=""
if [ "$PROTOCOL" = amneziawg ] && [ -n "$AWG_V3" ] && { [ ! -f "$PROFILE" ] || ! grep -q '^HeaderProtectionKey' "$CONF" 2>/dev/null; }; then
  NEW_PROFILE=1
fi
if [ ! -f "$CONF" ] || [ -n "$NEW_PROFILE" ]; then
  if [ -f "$CONF" ]; then
    note "Switching the VPN to AmneziaWG 3.1 (new port and profile, same server key and devices)."
    note "Devices with key files need to add their key again: the same key link gives the new settings."
    # Stopping writes the current peers into the file (SaveConfig); they are kept below.
    systemctl stop "$TOOL-quick@$IFACE" 2>/dev/null || true
    cp "$CONF" "$CONF.bak-$(date +%Y%m%d%H%M%S)"
  fi
  modprobe -r amneziawg 2>/dev/null || true
  if [ "$PROTOCOL" = amneziawg ] && [ -n "$AWG_V3" ]; then
    java -cp "$JAVA_CP" dev.jaganet.server.protocols.AwgParamsKt json > "$PROFILE.new"
    mv "$PROFILE.new" "$PROFILE" && chmod 600 "$PROFILE"
    PORT="$(java -cp "$JAVA_CP" dev.jaganet.server.protocols.AwgParamsKt port)"
  elif [ "$PROTOCOL" = amneziawg ]; then
    PORT=$AWG_PORT
  else
    PORT=$WG_PORT
  fi
  python3 - "$CONF" "$PROFILE" "$($TOOL genkey)" "$NODE_ADDR" "$PORT" "$SUBNET" "$WAN_IF" "$PROTOCOL" <<'PY'
import json, os, re, sys
conf, profile, newkey, addr, port, subnet, wan, proto = sys.argv[1:9]
old = open(conf).read() if os.path.exists(conf) else ""
m = re.search(r'^PrivateKey\s*=\s*(\S+)', old, re.M)
priv = m.group(1) if m else newkey            # the node's identity never changes
# Peers as saved by the old interface, with only the keys every version understands (the old
# kernel module wrote "AdvancedSecurity = off" per peer, which amneziawg-go rejects).
keep = ("PublicKey", "PresharedKey", "AllowedIPs", "Endpoint", "PersistentKeepalive")
peers = "\n".join(l for l in (old[old.index("[Peer]"):] if "[Peer]" in old else "").splitlines()
                  if not l.strip() or l.strip() == "[Peer]" or l.split("=")[0].strip() in keep) + "\n"
lines = ["[Interface]", f"PrivateKey = {priv}", f"Address = {addr}", f"ListenPort = {port}",
         # Peers are added by the backend at runtime; SaveConfig keeps them across clean restarts.
         "SaveConfig = true",
         f"PostUp = iptables -t nat -A POSTROUTING -s {subnet} -o {wan} -j MASQUERADE; iptables -A FORWARD -i %i -j ACCEPT; iptables -A FORWARD -o %i -j ACCEPT",
         f"PostDown = iptables -t nat -D POSTROUTING -s {subnet} -o {wan} -j MASQUERADE; iptables -D FORWARD -i %i -j ACCEPT; iptables -D FORWARD -o %i -j ACCEPT"]
if proto == "amneziawg" and os.path.exists(profile):
    client_only = {"I1", "I2", "I3", "I4", "I5"}
    lines += [f"{k} = {v}" for k, v in json.load(open(profile)).items() if k not in client_only]
with open(conf, "w") as f:
    f.write("\n".join(lines) + "\n\n" + peers)
os.chmod(conf, 0o600)
PY
fi
PORT="$(awk -F' *= *' '/^ListenPort/ {print $2; exit}' "$CONF")"
# An earlier run fell back to WireGuard: switch that interface off (same VPN subnet).
if [ "$PROTOCOL" = amneziawg ] && systemctl is-enabled -q wg-quick@wg0 2>/dev/null; then
  systemctl disable -q --now wg-quick@wg0 || true
fi
id jaganet >/dev/null 2>&1 || useradd --system --home "$APP_DIR" --shell /usr/sbin/nologin jaganet
# Leftover from an earlier installer version (it broke the interface start).
if [ -f "/etc/systemd/system/awg-quick@$IFACE.service.d/jaganet.conf" ]; then
  rm -rf "/etc/systemd/system/awg-quick@$IFACE.service.d"
  systemctl daemon-reload
fi
# The internet interface may be renamed (or the server moved): NAT always goes out the current one.
sed -i -E "s/(-s [0-9.\/]+ -o )[^ ]+( -j MASQUERADE)/\1$WAN_IF\2/g" "$CONF"
# A file saved by the old kernel module has "AdvancedSecurity" per peer: amneziawg-go rejects it.
sed -i '/^AdvancedSecurity[[:space:]]*=/d' "$CONF"
systemctl enable -q "$TOOL-quick@$IFACE"
systemctl restart "$TOOL-quick@$IFACE" || {
  journalctl -u "$TOOL-quick@$IFACE" -n 40 --no-pager -o cat
  fail "The VPN interface didn't start (log above). The previous config is saved next to $CONF (.bak-…)."
}
NODE_PUB="$(grep -m1 '^PrivateKey' "$CONF" | awk '{print $3}' | $TOOL pubkey)"
if [ "$PROTOCOL" = amneziawg ] && [ -f "$PROFILE" ]; then
  OBFUSCATION_JSON="$(cat "$PROFILE")"
else
  OBFUSCATION_JSON="$(python3 - "$CONF" <<'PY'
import json, re, sys
keys = {"Jc","Jmin","Jmax","S1","S2","S3","S4","H1","H2","H3","H4","I1","I2","I3","I4","I5","HeaderProtectionKey"}
out = {}
for line in open(sys.argv[1]):
    m = re.match(r'^([A-Za-z0-9]+)\s*=\s*(.+?)\s*$', line)
    if m and m.group(1) in keys: out[m.group(1)] = m.group(2)
print(json.dumps(out))
PY
)"
fi

# ------------------------------------------------------------------ database
step "Setting up the database"
systemctl enable -q --now postgresql
mkdir -p /etc/jaganet && chmod 750 /etc/jaganet
if [ ! -f "$ENV_FILE" ]; then
  DB_PASS="$(openssl rand -hex 24)"
  sudo -u postgres psql -q -c "DO \$\$ BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='jaganet') THEN CREATE ROLE jaganet LOGIN PASSWORD '$DB_PASS'; ELSE ALTER ROLE jaganet PASSWORD '$DB_PASS'; END IF; END \$\$;"
  sudo -u postgres psql -tAc "SELECT 1 FROM pg_database WHERE datname='jaganet'" | grep -q 1 || sudo -u postgres createdb -O jaganet jaganet
  cat > "$ENV_FILE" <<EOF
# Boop VPN backend settings. After changes: systemctl restart jaganet
PORT=4000
DATABASE_URL=jdbc:postgresql://127.0.0.1:5432/jaganet
DATABASE_USER=jaganet
DATABASE_PASSWORD=$DB_PASS
AUTH_SECRET=$(openssl rand -base64 48 | tr -d '\n')
PUBLIC_URL=https://$DOMAIN
OWNER_EMAIL=$OWNER_EMAIL
PROTOCOLS=$PROTOCOL
# Shows sign-in codes in the app while there is no email sending. Set 0 before real users arrive.
TEST_SHOW_SIGNIN_CODES=0
FREE_MONTHLY_GB=10
FREE_DEVICE_LIMIT=1
PRO_DEVICE_LIMIT=5
EOF
  chmod 640 "$ENV_FILE"
fi
env_set() { # KEY VALUE: replace or add a setting
  if grep -q "^$1=" "$ENV_FILE"; then sed -i "s|^$1=.*|$1=$2|" "$ENV_FILE"; else echo "$1=$2" >> "$ENV_FILE"; fi
}
env_default() { grep -q "^$1=" "$ENV_FILE" || echo "$1=$2" >> "$ENV_FILE"; }
env_set PROTOCOLS "$PROTOCOL"
# The address follows the server: a new IP (or JAGANET_DOMAIN) means new links everywhere.
if [ -n "${JAGANET_DOMAIN:-}" ] || grep -qE '^PUBLIC_URL=https://[0-9-]+\.sslip\.io/?$' "$ENV_FILE"; then
  env_set PUBLIC_URL "https://$DOMAIN"
fi
# Real mode by default: no sign-in codes on screen. The admin panel can turn
# test modes on deliberately (its choice is stored in the database and wins over this file).
# Payment settings already in this file stay. A reinstall must not switch sales off
# or drop Platega credentials: write a default only when the key is absent.
env_set TEST_SHOW_SIGNIN_CODES 0
env_default PAYMENT_PROVIDER ""
for k in PLATEGA_MERCHANT_ID PLATEGA_SECRET PLATEGA_PAYMENT_METHOD PLATEGA_API_URL; do
  env_default "$k" ""
done
for k in SMTP_HOST SMTP_PORT SMTP_USER SMTP_PASSWORD SMTP_FROM SMTP_SECURITY ALERT_EMAILS ALERT_TELEGRAM_CHAT_IDS CHANNEL_MBPS HOST_TRAFFIC_LIMIT_GB; do
  if [ -n "${!k:-}" ]; then env_set "$k" "${!k}"; fi
done
# Prices in minor units. Currency per language is CURRENCY_RU / CURRENCY_DE / CURRENCY_EN.
sed -i '/^CURRENCY=/d; /^PRICE_MONTHLY_MINOR=/d; /^PRICE_YEARLY_MINOR=/d' "$ENV_FILE"
env_default PRICE_RUB_MONTHLY 29900
env_default PRICE_RUB_YEARLY 249000
env_default PRICE_EUR_MONTHLY 499
env_default PRICE_EUR_YEARLY 3999
env_default CURRENCY_RU RUB
env_default CURRENCY_DE EUR
env_default CURRENCY_EN EUR
env_default DOWNLOADS_DIR "$APP_DIR/downloads"
if [ -n "${TELEGRAM_BOT_TOKEN:-}" ]; then env_set TELEGRAM_BOT_TOKEN "$TELEGRAM_BOT_TOKEN"; fi
# The bot's options (docs/WEB-AND-TELEGRAM.md): kept in the env file when given to the installer.
for k in TELEGRAM_MODE TELEGRAM_WEBHOOK_URL TELEGRAM_WEBHOOK_SECRET TELEGRAM_SUPPORT_CHAT_ID TELEGRAM_LOGIN_WIDGET TELEGRAM_API_URL TELEGRAM_PROXY; do
  if [ -n "${!k:-}" ]; then env_set "$k" "${!k}"; fi
done
mkdir -p "$APP_DIR/downloads" && chmod 755 "$APP_DIR/downloads"

# ------------------------------------------------------------------ service
step "Starting the backend"
id jaganet >/dev/null 2>&1 || useradd --system --home "$APP_DIR" --shell /usr/sbin/nologin jaganet
chgrp jaganet "$ENV_FILE" /etc/jaganet
# The backend adds and removes VPN peers with $TOOL, which needs root: allow exactly that
# (with a kernel module a capability would do, but userspace AmneziaWG uses a root-only socket).
TOOL_PATH="$(command -v "$TOOL")"
# Just the rule: Ubuntu 26.04's sudo (sudo-rs) rejects most "Defaults" options.
printf 'jaganet ALL=(root) NOPASSWD: %s\n' "$TOOL_PATH" > /etc/sudoers.d/jaganet.tmp
chmod 440 /etc/sudoers.d/jaganet.tmp
visudo -cqf /etc/sudoers.d/jaganet.tmp && mv /etc/sudoers.d/jaganet.tmp /etc/sudoers.d/jaganet
mkdir -p "$APP_DIR/bin"
printf '#!/bin/sh\nexec sudo -n %s "$@"\n' "$TOOL_PATH" > "$APP_DIR/bin/$TOOL"
chmod 755 "$APP_DIR/bin/$TOOL"
cat > /etc/systemd/system/jaganet.service <<EOF
[Unit]
Description=Boop VPN backend
After=network-online.target postgresql.service $TOOL-quick@$IFACE.service
Wants=network-online.target

[Service]
User=jaganet
EnvironmentFile=$ENV_FILE
Environment=JAVA_OPTS=-Xmx512m
# The free plan's speed limit for this machine's VPN, read by boop-traffic.
RuntimeDirectory=jaganet
Environment=SPEED_LIMITS_FILE=/run/jaganet/limits.json
ExecStart=$APP_DIR/server/bin/server
Restart=on-failure
RestartSec=3
# $APP_DIR/bin/$TOOL runs the real $TOOL through sudo (allowed for that one command only).
Environment=PATH=$APP_DIR/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin

[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable -q jaganet
systemctl restart jaganet
for i in $(seq 1 60); do curl -fsS http://127.0.0.1:4000/health >/dev/null 2>&1 && break; sleep 2; done
curl -fsS http://127.0.0.1:4000/health >/dev/null || { journalctl -u jaganet -n 30 --no-pager; fail "The backend didn't start (log above)."; }

# BitTorrent share of each device's traffic for the admin analytics: byte counts only.
install -m 755 "$APP_DIR/src/server/src/main/resources/node/traffic.py" "$APP_DIR/traffic.py"
cat > /etc/systemd/system/boop-traffic.service <<EOF
[Unit]
Description=Boop traffic classes (BitTorrent byte counts) and the free plan's speed limit
After=network-online.target $TOOL-quick@$IFACE.service

[Service]
Environment=IFACE=$IFACE TOOL=$TOOL_PATH LIMITS=/run/jaganet/limits.json
ExecStart=/usr/bin/python3 $APP_DIR/traffic.py
Restart=always
RestartSec=10

[Install]
WantedBy=multi-user.target
EOF
systemctl daemon-reload
systemctl enable -q boop-traffic
systemctl restart boop-traffic

# Register this machine as the VPN node (first run) or refresh its settings.
NODE_JSON="$(python3 -c "
import json, sys
p, port, key, iface, obf = sys.argv[1:6]
node = {'endpoint': '$PUBLIC_IP:' + port, 'publicIp': '$PUBLIC_IP', 'port': int(port), 'publicKey': key, 'interface': iface}
if p == 'amneziawg': node['obfuscation'] = json.loads(obf)
print(json.dumps({p: node}))
" "$PROTOCOL" "$PORT" "$NODE_PUB" "$IFACE" "$OBFUSCATION_JSON")"
sudo -u postgres psql -q -d jaganet -v node="$NODE_JSON" -v city="$CITY" -v cc="$COUNTRY" <<'SQL'
INSERT INTO servers (id, name, city, country_code, subnet, protocols, max_peers)
VALUES ('node-1', :'city', :'city', :'cc', '10.8.0.0/24', :'node'::jsonb, 250)
ON CONFLICT (id) DO UPDATE SET protocols = EXCLUDED.protocols, city = EXCLUDED.city, country_code = EXCLUDED.country_code;
-- A host name set in the admin panel stays in the key files' address.
UPDATE servers s SET protocols = (
  SELECT jsonb_object_agg(k, CASE WHEN v ? 'port' THEN v || jsonb_build_object('endpoint', s.endpoint_host || ':' || (v->>'port')) ELSE v END)
  FROM jsonb_each(s.protocols) AS e(k, v))
WHERE s.id = 'node-1' AND s.endpoint_host IS NOT NULL;
SQL

# ------------------------------------------------------------------ HTTPS
step "Setting up HTTPS (free certificate for $DOMAIN)"
# 1) Ubuntu's own package, 2) else the official static binary with a systemd unit.
if ! command -v caddy >/dev/null 2>&1; then
  apt-get install -y -q caddy >/dev/null 2>&1 || true
fi
if ! command -v caddy >/dev/null 2>&1; then
  ARCH="$(dpkg --print-architecture)"
  curl -fsSL "https://caddyserver.com/api/download?os=linux&arch=${ARCH}" -o /usr/bin/caddy
  chmod 755 /usr/bin/caddy
  id caddy >/dev/null 2>&1 || useradd --system --home /var/lib/caddy --create-home --shell /usr/sbin/nologin caddy
  mkdir -p /etc/caddy
  cat > /etc/systemd/system/caddy.service <<'UNIT'
[Unit]
Description=Caddy
After=network-online.target
Wants=network-online.target

[Service]
User=caddy
Group=caddy
ExecStart=/usr/bin/caddy run --environ --config /etc/caddy/Caddyfile
ExecReload=/usr/bin/caddy reload --config /etc/caddy/Caddyfile --force
TimeoutStopSec=5s
LimitNOFILE=1048576
AmbientCapabilities=CAP_NET_BIND_SERVICE

[Install]
WantedBy=multi-user.target
UNIT
  systemctl daemon-reload
fi
command -v caddy >/dev/null 2>&1 || fail "Couldn't install Caddy (the HTTPS server)."
mkdir -p /etc/caddy
# With a domain, the old <ip>.sslip.io address keeps working too: apps and key links handed out
# before the domain still point there. www.<domain> redirects when its DNS record exists.
SITES="$DOMAIN"
[ "$DOMAIN" = "$SSLIP_HOST" ] || SITES="$DOMAIN, $SSLIP_HOST"
cat > /etc/caddy/Caddyfile <<EOF
$SITES {
	reverse_proxy 127.0.0.1:4000
}
EOF
if [ "$DOMAIN" != "$SSLIP_HOST" ] && [ "$(getent ahostsv4 "www.$DOMAIN" 2>/dev/null | awk '{print $1; exit}')" = "$PUBLIC_IP" ]; then
  cat >> /etc/caddy/Caddyfile <<EOF

www.$DOMAIN {
	redir https://$DOMAIN{uri} permanent
}
EOF
fi
systemctl enable -q caddy
systemctl restart caddy

# Firewall: only if ufw is active (most cloud images leave it off).
if command -v ufw >/dev/null 2>&1 && ufw status | grep -q "Status: active"; then
  ufw allow 22/tcp >/dev/null; ufw allow 80/tcp >/dev/null; ufw allow 443/tcp >/dev/null; ufw allow "$PORT/udp" >/dev/null
fi

# jaganet-admin: a one-time sign-in link to the owner's admin panel (works only on this server).
cat > /usr/local/bin/jaganet-admin <<'EOF'
#!/bin/sh
# Prints a one-time link that signs the owner in on the website (valid 15 minutes).
exec curl -fsS http://127.0.0.1:4000/internal/owner-login
EOF
chmod 755 /usr/local/bin/jaganet-admin

ok=""
for i in $(seq 1 30); do curl -fsS "https://$DOMAIN/health" >/dev/null 2>&1 && { ok=1; break; }; sleep 3; done

step "Done"
note "Backend:       https://$DOMAIN   (health: https://$DOMAIN/health)"
[ -n "$ok" ] || note "               (the HTTPS certificate is still being issued; try the link again in a few minutes)"
note "VPN:           $PROTOCOL on UDP port $PORT"
note "Owner account: $OWNER_EMAIL"
note "Admin panel:   open this link within 15 minutes (new link any time: jaganet-admin)"
note "               $(/usr/local/bin/jaganet-admin 2>/dev/null || echo 'run jaganet-admin in a minute')"
note "Website:       https://$DOMAIN  (sign up, buy, VPN keys)"
if grep -q '^TELEGRAM_BOT_TOKEN=.' "$ENV_FILE"; then note "Telegram bot:  on"; else note "Telegram bot:  off (run again with TELEGRAM_BOT_TOKEN=… to turn it on)"; fi
[ -f "$APP_DIR/downloads/jaganet.apk" ] || note "Android app:   upload it to $APP_DIR/downloads/jaganet.apk to offer it for download"
note "Logs:          journalctl -u jaganet -f"
note "Update later:  run this same command again"

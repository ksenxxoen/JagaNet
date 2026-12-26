# Server

## Local

`./gradlew :server:sim`: embedded PostgreSQL, a simulated node (AmneziaWG, WireGuard and a demo
custom protocol), demo data, sign-in codes in API responses. Data is in memory unless
`SIM_DATA_DIR` is set.

## Production (single VPN server)

The control plane and the VPN node can share one Linux machine to start.

1. **PostgreSQL 14+**: `docker compose -f infra/docker-compose.yml up -d postgres` or a managed DB.
2. **AmneziaWG on the host**: install the kernel module and `awg` tools (Amnezia's packages for
   your distro) or run `amneziawg-go`. Generate an obfuscation profile:
   ```sh
   ./gradlew -q :server:awgParams
   ```
   Put the `awg-quick` lines in `/etc/amnezia/amneziawg/awg0.conf` with the node's private key,
   `Address = 10.8.0.1/24`, `ListenPort = 51821`, and enable IP forwarding + NAT.
3. **Register the node** in the `servers` table (`protocols` holds what devices need):
   ```sql
   INSERT INTO servers (id, name, city, country_code, subnet, protocols)
   VALUES ('fra-1', 'Frankfurt 1', 'Frankfurt', 'DE', '10.8.0.0/24',
     '{"amneziawg": {"endpoint": "vpn.example.com:51821", "publicKey": "<node public key>",
                     "interface": "awg0", "obfuscation": { …output of awgParams… }},
       "wireguard": {"endpoint": "vpn.example.com:51820", "publicKey": "<wg0 public key>", "interface": "wg0"}}');
   ```
   Use separate subnets per interface if you run both `awg0` and `wg0`.
4. **Run the server**: `./gradlew :server:installDist`, then run
   `server/build/install/server/bin/server` with the variables from `server/.env.example`, under
   systemd (`infra/jaganet.service`). It needs `CAP_NET_ADMIN` to call `awg`/`wg`.
5. Put it behind HTTPS (Caddy, nginx) and set `PUBLIC_URL`.

### Website and mini app

The jar carries one web interface: the React build of `web/` (docs/WEB-FRONTEND.md), made by
`:server:build` / `:server:installDist` with Gradle's own Node. It serves the website on `/` and the
Telegram mini app on `/tg/app` and `/tg/open`, with their files in `/ui/assets/`.

- The old interface and its rollback switch `WEB_UI` were removed in W-11 (#128), after the new one
  was confirmed in production. A `WEB_UI` line left in the environment file is ignored; delete it.
  Going back to the old interface means deploying an older release.
- The preview addresses of the switch (`/next/`, `/tg/app-next`, `/tg/open-next`) lead to `/`,
  `/tg/app` and `/tg/open`, keeping `?…` and `#…`, so saved links keep working.
- The server's own pages (`/k/…`, the test checkout, "payment received", `/privacy`, `/terms`) are
  rendered by the server with `server/src/main/resources/web/pages.css` and `favicon.svg`.
- The website keeps the session in `localStorage` (`token`, `lang`, `ref`…); the mini app signs in
  with Telegram each time and keeps nothing.

`PROTOCOLS=amneziawg,wireguard,vless` sets which drivers run and their preference order. A server
whose environment file still says `amneziawg,wireguard` serves no VLESS nodes: add `vless` (last).

## More VPN nodes (other machines)

The main server stays the control plane; extra machines only run AmneziaWG and a small agent.

1. Admin panel → **Nodes** → **New node**: name, city, two-letter country, device limit and,
   ideally, a host name in your own domain (`de1.vpn.example.com`, DNS A record to the machine,
   TTL 300).
2. Under **Server**, enter the new machine's address and its root password (or an OpenSSH
   private key; another user works if it has sudo without a password) and press **Create and
   install**. The main server connects over SSH and runs the node installer; the step and the
   output are shown live, and in about 2 to 10 minutes the node is online. The password is used
   for this one run and never stored. The server's SSH host key is accepted on first contact and
   shown in the log.

   To install by hand instead ("Create, I'll install by hand"), run the shown command as root:
   ```sh
   curl -fsSL https://<main>/node/install.sh | JAGANET_URL=https://<main> NODE_TOKEN=<token> bash
   ```
   Either way the installer sets up AmneziaWG (kernel module, else `amneziawg-go`, else plain
   WireGuard), registers, writes `awg0.conf`, opens the port and starts `jaganet-node`
   (`/opt/jaganet-node/agent.py`).
3. The agent long-polls the peer list (`/v1/node/peers`) and applies changes with `awg set`, and
   sends traffic counters and load every minute (`/v1/node/report`).

The node's identity (private key, obfuscation, subnet) is kept encrypted on the main server, not
only on the machine.

**When a node dies.** After 3 minutes without a report it shows "No contact", the status page
raises an alert and the node gets no new devices.
- JagaNet app: devices get a fresh config from another node on the next connect.
- Key files (AmneziaVPN and others): Nodes → Edit → **Move to another server**: enter the new
  machine's address and password and press Install (or "Show the command instead"). The old
  machine stops serving the node; the new one comes up with the same key, obfuscation and
  devices. With a host name, point the DNS record to the new address and key
  files keep working unchanged; without one, the IP in the files is old and users must download
  them again.

Logs on a node: `journalctl -u jaganet-node`, `awg show`.

### Updating the agent (version 2, issue #39)

Agent version 2 also reports where clients connect from (the AmneziaWG peer endpoint; for VLESS the
users' online IPs from Xray) and its own version, for the admin panel's user card and dashboard.
The panel works with old agents too: their nodes show "old" in the Agent column and their devices
show no IP. To update a node (AmneziaWG or VLESS), as root on it:
```sh
curl -fsSL https://<main>/node/agent.py -o /opt/jaganet-node/agent.py && systemctl restart jaganet-node
```
Nothing else changes (env file, service, Xray). For VLESS IPs add `"statsUserOnline": true` to the
policy level in Xray's config and restart Xray once (the agent puts the users back within 25 s).
An old panel ignores what a new agent adds, so the order of updating does not matter.

## VLESS nodes (Xray, VLESS+Reality)

A VLESS node runs Xray-core (26.x or newer) set up by you; the main server never sees its
Reality private key. The agent only adds and removes users through Xray's API, never restarts
Xray and never edits its config. For the panel and the apps the node is the address the apps
connect to: in a cascade (entry ru1 → exit fi1) that is the entry, and the exit is the entry's
own business. Parameter format for the apps: docs/ARCHITECTURE.md, "VLESS+Reality".

1. **Xray config** on the node (`/usr/local/etc/xray/config.json`), next to your inbounds and
   outbounds. The API listens on localhost only; users are told apart by `email` (= their UUID),
   and per-user traffic needs the `stats` and `policy` sections:
   ```json
   {
     "api": {"tag": "api", "listen": "127.0.0.1:10085", "services": ["HandlerService", "StatsService"]},
     "stats": {},
     "policy": {"levels": {"0": {"statsUserUplink": true, "statsUserDownlink": true, "statsUserOnline": true}}},
     "inbounds": [
       {"tag": "vision", "port": 443, "protocol": "vless",
        "settings": {"clients": [], "decryption": "none"},
        "streamSettings": {"network": "raw", "security": "reality",
          "realitySettings": {"dest": "127.0.0.1:4443", "serverNames": ["ru1.vpn.example.com"],
            "privateKey": "<xray x25519: PrivateKey>", "shortIds": ["a1b2c3d4"]}}},
       {"tag": "xhttp", "port": 8443, "protocol": "vless",
        "settings": {"clients": [], "decryption": "none"},
        "streamSettings": {"network": "xhttp", "xhttpSettings": {"path": "/<secret>", "mode": "auto"},
          "security": "reality",
          "realitySettings": {"dest": "127.0.0.1:4443", "serverNames": ["ru1.vpn.example.com"],
            "privateKey": "<the same private key>", "shortIds": ["a1b2c3d4"]}}}
     ]
   }
   ```
   `dest` is a real TLS 1.3 site (here your nginx on 127.0.0.1:4443 with its own certificate for the `serverNames`
   domain); Reality needs it even for valid clients. Users added through the API live in memory
   only: the agent puts them all back within 25 seconds after Xray restarts. Users you keep in
   `clients` yourself (emails that are not UUIDs) are left alone.
2. **Admin panel** › Nodes › New node › Protocol *VLESS+Reality (Xray)*: the inbounds' public data
   (address for the apps, SNI, Reality public key, i.e. the `Password` line of `xray x25519`, short
   ids, fingerprint `firefox`, Vision port, XHTTP port, path and mode). docs/ADMIN.md has the fields.
3. **Agent**: run the shown command as root on the node (or press Create and install):
   ```sh
   curl -fsSL https://<main>/node/install.sh | JAGANET_URL=https://<main> NODE_TOKEN=<token> PROTOCOL=vless bash
   ```
   With `PROTOCOL=vless` the installer installs no VPN: it checks that `xray api` answers and that
   every inbound tag exists, registers the machine's address, and starts the agent. Optional
   variables: `XRAY_BIN` (default: `xray` on the PATH), `XRAY_API` (`127.0.0.1:10085`),
   `XRAY_INBOUNDS` (`vision,xhttp`), `XRAY_SERVICE` (`xray.service`). By hand, without the
   installer, the same two files:

   `/etc/jaganet-node/env` (mode 600):
   ```sh
   JAGANET_URL=https://<main>
   NODE_TOKEN=<token from the panel>
   PROTOCOL=vless
   XRAY_BIN=/usr/local/bin/xray
   XRAY_API=127.0.0.1:10085
   # Inbound tags, in any order. "tag:flow" sets the flow; without it the panel's flow for that
   # tag is used (Vision on TCP, none on XHTTP).
   XRAY_INBOUNDS=vision,xhttp
   WAN_IF=eth0
   ```
   `/etc/systemd/system/jaganet-node.service`:
   ```ini
   [Unit]
   Description=Boop node agent (VLESS, Xray API)
   After=network-online.target xray.service
   Wants=network-online.target

   [Service]
   ExecStart=/usr/bin/python3 /opt/jaganet-node/agent.py
   Restart=always
   RestartSec=5

   [Install]
   WantedBy=multi-user.target
   ```
   with `/opt/jaganet-node/agent.py` from `https://<main>/node/agent.py`, then
   `systemctl daemon-reload && systemctl enable --now jaganet-node`. A node without the
   registration step gets online with its first report.
4. **Check**: `journalctl -u jaganet-node -f` shows `xray users: N now, …`;
   `xray api inbounduser --server=127.0.0.1:10085 -tag=vision` lists the UUIDs;
   `xray api statsquery --server=127.0.0.1:10085 -pattern 'user>>>'` the counters the agent sends;
   `xray api statsonlineiplist --server=127.0.0.1:10085 -all` the users' client IPs (needs
   `"statsUserOnline": true`; without it the admin panel just shows no IPs for VLESS keys).

The agent (same file, same `User-Agent: BoopNodeAgent/2`, same `JAGANET_URL` / `NODE_TOKEN`) runs
AmneziaWG nodes exactly as before when `PROTOCOL` is `amneziawg` or `wireguard`. The main server
needs `vless` in `PROTOCOLS` (the default list has it). Apps get VLESS nodes only when they ask
`GET /v1/servers?supportedProtocols=…,vless`; older apps never see them.

### Several VLESS nodes

Every user's VLESS key works on every active VLESS node with *In subscriptions* on (issue #41):
the panel hands each node's agent all users, so nothing is needed on the node beyond the setup
above. A new node gets everyone within seconds of its agent starting; a node switched off or
hidden in the panel drops them at once. The subscription (`/k/<token>/vless`) lists the nodes in
the panel's order with their names; v2rayNG and Hiddify get links, Happ and v2RayTun full Xray
configs, sing-box and Clash Meta clients a profile; all but the links have an "Самый быстрый 🚀"
entry. Optional: `SUPPORT_URL` in `/etc/jaganet/env` for the subscription's `support-url`
(default: the Telegram bot, else the site). `SUBSCRIPTION_UPDATE_INTERVAL_HOURS` (default 3)
is the `profile-update-interval` header: how many hours a client waits before refreshing the subscription.

The Xray configs and the profiles also carry DNS and a QUIC block (issue #59); each part has a
switch in `/etc/jaganet/env`, all on by default except `VLESS_SUB_REGIONAL_DIRECT`:

| Variable | Default | What it does |
|---|---|---|
| `VLESS_SUB_DNS` | `https://1.1.1.1/dns-query,https://8.8.8.8/dns-query` | Remote DNS of the clients: DNS over HTTPS through the tunnel, comma-separated `https://` addresses; `off` leaves DNS to the clients. No fake DNS, so Android's Private DNS check keeps working. |
| `VLESS_SUB_BLOCK_QUIC` | on | UDP 443 (QUIC) blocked in the clients, so apps use TCP at once. `0` turns it off. |
| `VLESS_SUB_XRAY_JSON` | on | Happ (1.63.1+) and v2RayTun get Xray configs, plus their `routing` header. `0`: links again, with the same header (Happ: DNS, v2RayTun: the QUIC block), unless `VLESS_SUB_REGIONAL_DIRECT` is on (then they still get the Xray configs so each entry carries the regional rules). |
| `VLESS_SUB_REGIONAL_DIRECT` | **off** | `1`/`on`: regional direct routing in the clients (JAG-7): the home region's zones and `geoip:ru`, big portals, banks and payment services, IP-checker pages go direct; `4pda`, `habr` and a few more are forced through the tunnel and win over the direct rules. Xray configs get the rules and `domainStrategy: IPIfNonMatch` (Happ and v2RayTun get those configs even if `VLESS_SUB_XRAY_JSON=0`); the second DoH server is used only for those direct domains and goes direct, the first stays the remote DNS through the tunnel; `dns.hosts` bootstraps DoH names; the Happ/v2RayTun `routing` header stays consistent with the configs; sing-box (domains only, no geo rule) and Clash (`GEOIP,RU`) get them too. Lists: `RegionalRouting.kt`. |
| `VLESS_SUB_REGIONAL_DIRECT_EXTRA` | empty | Comma-separated domains added to the direct list (a name and its subdomains). |
| `VLESS_SUB_REGIONAL_PROXY_EXTRA` | empty | Comma-separated domains added to the forced-through-the-tunnel list. |
| `VLESS_SUB_ANNOUNCE` | empty | Text for Happ's `announce` header (shown at the top of the subscription). Line breaks as `\n`, or a `base64:` value; `off` or empty: no header. Describe only the badges actually used on the entries. An XHTTP backup of a location is named with the suffix ` XHTTP` instead of "(backup)". A `display_name` like `Нидерланды #1 ⚡` is shown with a leading country-flag emoji (`🇳🇱 Нидерланды #1 ⚡`) so Happ can draw the flag; a name that already starts with a flag is left as-is. Balancing entries do not get a country flag. |
| `VLESS_ENTRY_BLOCK_QUIC` | on | The UDP 443 block in a cascade entry's balancer fragment (below). `0` leaves it out. |
| `VLESS_ENTRY_TRANSPORT` | `tcp` | How a cascade entry links to its exits: `tcp` (Reality Vision) or `xhttp` (the exit's XHTTP inbound; falls back to Vision if the exit has none). See "Entry → exit link". |
| `VLESS_ENTRY_MUX` | off | `1`/`on`: Xray mux on the entry's XHTTP outbounds (never on Vision). |
| `VLESS_ENTRY_PROBE_INTERVAL` | `1m` | The observatory's probe interval (`30s`, `1m`, `5m`...). Probes run one at a time. |

#### Geo file mirrors

Happ's routing profile uses `geoip:` rules when regional direct routing is on. Without
`Geoipurl` and `Geositeurl` the app downloads those files from its own default source. Some
clients cannot reach that source: the profile then shows a geo download error and the rules
do not apply. Set the variables below to name a mirror the client can reach. v2RayTun reads
the same URLs from the `geoipurl` and `geositeurl` response headers (it has no such fields in
its routing object). With neither URL set, the profile and the headers are unchanged.

| Variable | Default | What it does |
|---|---|---|
| `VLESS_SUB_GEO_URL_HOME` | unset | Base URL of the mirror for clients whose address is in the home region. A trailing slash is added if you omit it. The profile appends `geoip.dat` and `geosite.dat`. |
| `VLESS_SUB_GEO_URL_OTHER` | unset | The same, for every other client address. If only one of the two is set, every client gets that one. |
| `GEO_HOME_CIDRS_FILE` | unset | Text file, one CIDR per line (IPv4 and IPv6; a line without a prefix is a single address; `#` starts a comment). Used only when both URLs are set. Reloaded when the file's size or modification time changes. A missing file matches nobody, so every client gets `VLESS_SUB_GEO_URL_OTHER`. The address is the one the panel already uses behind its proxy (the first `X-Forwarded-For` hop, otherwise the connection). |
| `GEO_FILES_DIR` | unset | Directory served at `GET /geo/geoip.dat` and `GET /geo/geosite.dat` (streamed; `application/octet-stream`, `Content-Length`, `Last-Modified`, `ETag`, `Cache-Control`). Unset, or a missing file: 404. Also the clock for Happ's `LastUpdated`. |
| `GEO_FILES_SOURCE_URL` | unset | Base URL the panel downloads `geoip.dat` and `geosite.dat` from, about once a week, and again an hour later if a download fails. Both this and `GEO_FILES_DIR` must be set or the refresh does not run. Each file is checked against the published `<name>.sha256sum` (`<hex>  <name>`). Both must match before the previous files are replaced (temp file, then rename). A failure keeps the previous files and logs a warning. Suggested value: `https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/` |

`LastUpdated` is a unix time (seconds, as text) on the Happ profile. Happ re-downloads geo
files only when it is greater than the value it stored. It follows the newer of the two files
in `GEO_FILES_DIR`, and it differs for the two mirrors, so a newer file or a different mirror
makes the client import the profile again. With no files in the directory yet it is a stable
value derived from the chosen URLs. Point `GEO_FILES_DIR` at a copy the refresh updates even
when clients download from another host, or `LastUpdated` will not move when those files change.

**Panel serves the files.** On the panel host:

```sh
sudo mkdir -p /var/lib/jaganet/geo
sudo chown jaganet:jaganet /var/lib/jaganet/geo
```

Add to `/etc/jaganet/env` (the home URL is this panel: `PUBLIC_URL` + `/geo/`; the other URL
is whatever mirror clients outside the home region should use; both must be https in production):

```sh
GEO_FILES_DIR=/var/lib/jaganet/geo
GEO_FILES_SOURCE_URL=https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/
VLESS_SUB_GEO_URL_HOME=https://<public-host>/geo/
VLESS_SUB_GEO_URL_OTHER=https://<other-mirror>/geo/
GEO_HOME_CIDRS_FILE=/var/lib/jaganet/geo/home.cidrs
```

Put the home-region CIDR list in that file (or let the script below fill it), then restart
the panel. It downloads both files at startup and then about once a week. Check:
`curl -fsSI https://<public-host>/geo/geoip.dat` shows `200`, `content-length`, `etag` and
`last-modified`.

**A separate static host.** Use this when the panel should not be the mirror. Copy
`deploy/geo-refresh.sh` to `/usr/local/sbin/geo-refresh.sh` (`chmod 755`) and
`deploy/geo-refresh.service` plus `deploy/geo-refresh.timer` to `/etc/systemd/system/`.
`/etc/jaganet/geo.env` holds `GEO_FILES_DIR`, `GEO_FILES_SOURCE_URL`, and optionally
`GEO_HOME_CIDRS_URL` (a text list) with `GEO_HOME_CIDRS_FILE` (where to write it). Then
`systemctl daemon-reload && systemctl enable --now geo-refresh.timer`. Serve the directory
over https and put that base URL in `VLESS_SUB_GEO_URL_HOME` or `VLESS_SUB_GEO_URL_OTHER`.
Run only one writer per directory: either the panel's refresh or this timer, not both.
The CIDR URL is read by the script only; the panel only watches the file.

**XHTTP tuning per node (JAG-7).** A node's XHTTP transport may carry `xhttp` (client-side tuning), set
through the admin API (`PUT /admin/nodes/{id}`, `vless.transports[].xhttp`; the form has no field and
keeps it on edit). Unset = nothing is added, clients keep their defaults. Values are numbers or
`from-to` ranges as Xray reads them:

```json
{"type": "xhttp", "port": 8443, "path": "/<secret>", "mode": "packet-up",
 "xhttp": {"preset": "browser",
           "xPaddingBytes": "50-355", "scMaxEachPostBytes": "150000", "scMinPostsIntervalMs": "15",
           "xmux": {"maxConnections": "1", "cMaxReuseTimes": "0", "hMaxRequestTimes": "0", "hMaxReusableSecs": "580-666"}}}
```

`preset: "browser"` fills what is not set: padding `50-355`, 150 KB upload chunks, xmux over one
connection reused for about ten minutes (`580-666` s); any field set next to it wins. The tuning goes
into the Xray configs (`xhttpSettings.extra`) and into the share link (`extra=<JSON>`, Xray's XHTTP link
format). sing-box and Clash profiles carry no XHTTP; the Boop apps ignore the field. The node's own
inbound must accept the chunk: `scMaxEachPostBytes` is the client's upload chunk, the inbound's limit
is 1000000 by default. Checked with the node settings (400 `transports.xhttp.<field>` on a bad value).

`?format=json`, `?format=base64`, `?format=singbox` or `?format=clash` on the subscription URL
picks the format whatever the app.

### Cascade (server-side balancer)

Optional, off unless `VLESS_BALANCER=1` is in `/etc/jaganet/env`. An **entry** node takes the
users and sends their traffic on to the fastest **exit** (Xray `balancers` with `leastPing` and the
`observatory`). Both are ordinary VLESS nodes in the panel (each with its agent, set up as above).

1. In the panel mark the entry *Cascade: Entry* and each exit *Cascade: Exit*. Set an exit's
   *In subscriptions* to No if users should not connect to it directly. The panel gives the entry
   its own Xray user (a UUID, `servers.cascade_uuid`); the exits' agents add it to their inbounds
   within seconds, like any user. Nothing secret moves: the panel has only the exits' public
   parameters (address, port, Reality public key, short id, SNI).
2. Entry's form › **Balancer** › *Show the Xray settings* (or
   `GET /v1/admin/nodes/<entry id>/balancer` as the owner) gives a JSON fragment:
   ```json
   {
     "outbounds": [{"tag": "boop-exit-<exit id>", "protocol": "vless",
       "settings": {"vnext": [{"address": "fi1.example.com", "port": 443,
         "users": [{"id": "<entry's UUID>", "encryption": "none", "flow": "xtls-rprx-vision"}]}]},
       "streamSettings": {"network": "tcp", "security": "reality",
         "realitySettings": {"serverName": "fi1.example.com", "fingerprint": "firefox",
           "publicKey": "<exit's Reality public key>", "shortId": "a1b2c3d4"}}},
       {"tag": "boop-block", "protocol": "blackhole"}],
     "routing": {"balancers": [{"tag": "boop-exits", "selector": ["boop-exit-"], "strategy": {"type": "leastPing"}, "fallbackTag": "boop-exit-<first exit id>"}],
       "rules": [{"type": "field", "inboundTag": ["vision", "xhttp"], "network": "udp", "port": "443", "outboundTag": "boop-block"},
         {"type": "field", "inboundTag": ["vision", "xhttp"], "balancerTag": "boop-exits"}]},
     "observatory": {"subjectSelector": ["boop-exit-"], "probeUrl": "https://www.gstatic.com/generate_204",
       "probeInterval": "1m", "enableConcurrency": false}
   }
   ```
3. On the entry, merge it into `/usr/local/etc/xray/config.json` by hand: append the `outbounds`
   after your own (keep your first outbound, it stays the default for everything else), add
   `routing.balancers`, put the rules **first** in `routing.rules` in the fragment's order, the
   UDP 443 block before the balancer's rule (before any rule that would catch the users' traffic;
   keep the `api` rule above them if you have one), and add `observatory`. The UDP 443 block
   (`boop-block`, issue #59) makes QUIC fail at once so the users' apps use TCP; if you added such a
   rule by hand earlier, replace it with the fragment's. `VLESS_ENTRY_BLOCK_QUIC=0` in
   `/etc/jaganet/env` leaves it out of the fragment. Then
   `xray run -test -c /usr/local/etc/xray/config.json` and `systemctl restart xray`; the agent puts
   the users back within 25 seconds.
4. Check: `journalctl -u xray` shows the observatory's probes; on an exit
   `xray api inbounduser --server=127.0.0.1:10085 -tag=vision` lists the entry's UUID.
5. Optional, for the status page (`#/status`): add `"RoutingService"` to the entry's
   `api.services`. The agent (version 3) then reports which exit the balancer selects now
   (`xray api bi -json boop-exits`) and the map shows it. Without it the page shows the exits'
   own health only. Exit pings are not shown: Xray has no command for the observatory's results.

#### Entry → exit link (issue #109)

*No leak to `direct`.* The balancer has a `fallbackTag` (the first exit). If the observatory marks
every exit dead, Xray otherwise sends the users' traffic to the config's first outbound, normally
`direct`, i.e. out of the entry itself. With the fallback it keeps using an exit (slow or failing,
but never from the wrong country). Your own `direct` rules (panel host, your domain) are untouched;
keep them above the fragment's rules.

*Transport* (`VLESS_ENTRY_TRANSPORT`; clients are not affected, they only see the entry):

| Option | Latency | Stability | Notes |
|---|---|---|---|
| `tcp` (default) | best: one TCP+Reality connection per user stream | can degrade on a path that drops or throttles long-lived or many short TCP flows | Vision, no mux |
| `xhttp` | a bit higher (HTTP framing, padding) | better: `xmux` reuses a few connections (concurrency 16-32, reuse limits), padding 100-1000 bytes | exit needs an XHTTP transport in its node settings |
| `xhttp` + `VLESS_ENTRY_MUX=1` | similar | fewer connections still | Xray mux; not combinable with Vision, so XHTTP only |

Latency first, so `tcp` stays the default; switch to `xhttp` for a relay whose link to the exits
degrades after a few connections. Fragment, repeat step 3, restart Xray.

*Observatory:* `leastPing` needs probes, but each probe is a short HTTPS connection through the exit.
The default is one per minute per exit, run one at a time (`enableConcurrency: false`);
`VLESS_ENTRY_PROBE_INTERVAL` changes it. Do not use 10 s: that alone makes many short connections.

*Diagnostics:* on the entry run `scripts/node/relay-exit-diag.sh [N] [config]`. It starts a throw-away
Xray per `boop-exit-*` outbound, makes N requests in a row and prints success, average/max latency
and the socket's retransmit counters. It prints no keys, UUIDs or short ids.

Get the fragment again and repeat step 3 after adding, removing or switching off an exit, or after
changing an exit's address or keys. To undo: remove the outbounds `boop-exit-*`, the balancer
`boop-exits`, its rules, `boop-block` and `observatory`, restart Xray, and set the nodes' *Cascade* back to None.
With `VLESS_BALANCER=1` the entry also leads every subscription as "⚡ Авто" (its *Location name*
if set) and the apps' list names it "Авто".

Sticky exit assignments (`STICKY_BALANCER_ENABLED`, on by default when the balancer is on) pin
each user on an entry to one exit outbound tag. The panel scores exits from live CPU, steal,
hop latency, probe failures and bandwidth only. A degraded exit stops receiving new users and
then drains a batch after a cooldown; a dead exit fails over at once. The peer list may include
`exitRouting`; agent version 6 applies it with `xray api adrules` only when `XRAY_STICKY_ROUTING=1`
and reports `routingRevision`. Older agents ignore the extra field. Set `STICKY_BALANCER_ENABLED=0`
to leave leastPing in charge. Concurrent IP limits on the agent stay off unless `XRAY_IP_LIMIT=1`.

## AmneziaWG 3.1

Servers run AmneziaWG 3.1, the profile the AmneziaVPN app installs on its own servers: the first
packet of each handshake looks like a DNS answer (I1), message headers are encrypted
(HeaderProtectionKey), packets get random trailers and padding, and the UDP port is random.
AmneziaWG 1.0 profiles (junk sizes and headers only, port 51821) are recognized by some mobile
networks: the first handshake gets through, then the connection is cut.

- The installer builds the current `amneziawg-tools` and `amneziawg-go` from source (the PPA
  kernel module lags behind and is switched off) and records the versions in
  `/opt/jaganet/awg-userspace.txt`. `AWG_REBUILD=1` builds them again.
- An older server is switched over on the next installer run: same server key, same devices, a
  new profile and port (the old config is kept as `awg0.conf.bak-…`). Key links show the new
  settings at once; devices with key files add their key again from the same link. The JagaNet
  app picks the new settings up on its next connect.
- The full profile, client-only keys included, is in `/etc/amnezia/amneziawg/awg0.profile.json`.

# Admin panel, real mode and monitoring

## Real mode (default)

The installer turns test modes off: sign-in codes are never shown on screen and there is no
test checkout. Until something is set up, the products say so instead of pretending:

| Missing | What people see |
| --- | --- |
| E-mail (SMTP) | "Sign-in by e-mail is temporarily unavailable"; the website offers sign-in through the Telegram bot (`/login`) |
| Payment service | "Payments are temporarily unavailable" on the website, in the bot |
| Store purchases (App Store, Google Play) | "In-app purchases are temporarily unavailable" in the apps |

The owner can turn test modes on deliberately in the admin panel (shown with a warning).

## Getting into the admin panel

On the server: `jaganet-admin` prints a one-time link (15 minutes) that signs the owner
(`OWNER_EMAIL`) in on the website. The installer prints one at the end. It works only on the
server itself (127.0.0.1, not through the web proxy).

Website `#/admin` (owners only; the React screens in `web/src/features/admin/`, docs/WEB-FRONTEND.md):

- **Dashboard** (issue #39, the default tab): users in total and new in 24 hours, with access now
  (paid, gift, invite reward or admin grant; the owner not counted), blocked, ending in 3 days,
  devices and users online now (seen in the last 3 minutes); revenue today, in 7 and in 30 days per
  currency, payments and new paying users in 30 days; every server with its state (as on Nodes),
  devices of its limit, online, traffic in 24 hours, its agent's last report and version ("old"
  for agents before version 2, which send no client addresses); users over the sharing threshold
  and users whose access ends in 3 days. **Sharing threshold**: more different client IPs in
  24 hours than this (default 5, 1 to 100) marks a subscription as possibly shared.
- **Users** (issue #39): search by e-mail (or part of it), Telegram id, Telegram @username (once a
  username column exists, see below), user or device id, VLESS key UUID, a key link or its token,
  client IP (also `[v6]:port` / `ip:port`), or the admin note; empty shows the newest 50. The user
  card: e-mail, Telegram, sign-up, state (active, free, free period over, expired, blocked), plan,
  **current period since** (start of the running subscription, followed back through back-to-back
  ones), **access until** (end of any active time), **paid until** (end of bought time only: gifts,
  invite rewards and admin grants don't count), devices of the limit, data this month, devices and
  IPs seen in 24 hours, who invited them (`users.referred_by`, empty until then) and how many they
  invited, the admin note (`users.note`, the same field test accounts use), every subscription
  (purchase, admin, gift, test account, invite reward, store; upcoming / active / expired) with its
  amount, every order, devices and keys (Boop app, key for other apps, VLESS key) with node,
  protocol, last connection (AmneziaWG handshake, VLESS: when its counters last moved), last client
  IP and when, all IPs in 24 hours, traffic in 24 hours and in total, the VLESS UUID and the start of
  the key link's token (never the whole token), and the admin log for this user.
  **Actions**, each written to the admin log (who, when, what, old and new values):
  - *Extend by N days* (1 to 3650): a subscription on the user's current terms (Pro defaults if
    none) after any time left; *Free period* N days on a chosen plan, also after any time left.
    Both are stored as `source 'test'`, `external_id 'admin:<uuid>'`: not counted as sales.
  - *Change plan*: the chosen plan's devices and data on the current and later subscriptions (the
    dates stay; the old plan name is in the log). Refused without a subscription.
  - *Block* (with a reason) / *Unblock*: a blocked user gets 403 "This account is blocked" on every
    API call (sessions stay), their peers are left out of every node's peer list (agents remove
    them at once), this machine's own interface drops them, and the VLESS key turns off. Keys,
    devices and subscriptions stay, so unblocking brings everything back (same VLESS UUID). The
    owner can't be blocked. Columns `users.blocked_at`, `users.blocked_reason`.
  - *Reissue key*: VLESS key: a new UUID and link token, the old UUID leaves its node at once;
    key for other apps: a new key pair and link on the same node (another one if that is full),
    the old peer is replaced in the same step; a Boop app makes its own keys, so it is asked for a
    new pair (`rekey`) and its old peer goes when it provisions the new one.
  - *Remove* a device or key (as the user would; the VLESS key comes with access and is reissued
    instead).
- **Payments** (issue #39): every order with buyer, time (paid, else created), what was bought (the
  plan as it was when ordered), amount, channel and payment service, status (paid, awaiting
  payment, cancelled); filters by period (UTC days, by payment time), status and e-mail / order
  id; totals for the filter (revenue per currency, paid, awaiting, cancelled, new paying users:
  users whose first paid order is in the filter) and revenue today / 7 / 30 days. **Download CSV**:
  the same rows (up to 50 000; UTF-8 with BOM, comma separated, amount with a dot; cells starting
  with `= + - @` are prefixed with `'` so spreadsheets don't run them). The table shows 500.
- **Admin log** (issue #39): the latest 500 admin actions on users (and threshold changes).

Client addresses: agents since version 2 send the AmneziaWG peer endpoint and, for VLESS, the
users' online IPs from Xray (`statsonlineiplist -all`, or per user on older Xray builds; needs
`"statsUserOnline": true`, docs/SERVER.md). The panel stores the latest per tunnel
(`tunnels.last_ip`, `last_ip_at`) and every address per device with when it was seen in
`client_ips`, kept 7 days (hourly cleanup); only addresses and times, no destinations. Old agents
keep working, their devices just show no IP. Telegram usernames: the search and the card use a
`users.telegram_username` (or `tg_username`) column if one exists (issue #38 adds it); without it,
Telegram search is by numeric id. API (owner only, 403 for others): `GET /v1/admin/control/dashboard`,
`GET|PUT /v1/admin/control/settings` `{sharingThreshold}`, `GET /v1/admin/control/audit?user=`,
`GET /v1/admin/users?q=&server=`, `GET /v1/admin/users/{id}`, `POST /v1/admin/users/{id}/extend|grant`
`{days, tariffId?, comment?}`, `POST …/plan` `{tariffId}`, `POST …/block` `{reason}`,
`POST …/unblock`, `PUT …/note` `{note}`, `POST …/devices/{device}/reissue`,
`DELETE …/devices/{device}`, `GET /v1/admin/payments?from=&to=&status=&q=`,
`GET /v1/admin/payments.csv` (same filters). Migration V20.

- **Money**: revenue per currency, paid orders, new subscriptions, renewals, active subscribers,
  recurring revenue, unpaid checkouts, by channel and plan, daily charts, recent payments.
- **Plans**: the tariff builder. Any number of tariffs: name, length in days or months, price in
  rubles and euros, devices, data per month (empty = unlimited), badge, order, status. Changes
  apply to new purchases only; bought subscriptions keep their terms. Tariffs are archived, not
  deleted. Below: free plan limits and invite rewards.
- **Invite rewards** (issue #40): in Referral program → «Награды за приглашения» (`#/invite?view=admin`):
  days for the inviter, when to reward (first payment or sign-up), days for the friend, monthly
  limit; totals, top inviters, every reward with its anti-fraud flag, cancelling a reward. See
  [WEB-AND-TELEGRAM.md](WEB-AND-TELEGRAM.md#invite-a-friend-get-14-days-issue-40).
- **Connection failures**: failed connections the Boop apps report (`handshake_failed`: the node
  never answered; `no_rx`: a working tunnel went quiet), the latest 200 with user, device, node,
  the node's address, the app's reason (`blocked`, `offline`, `no_handshake`, `no_rx`,
  `stale_handshake`), network kind and app version; filters by node and user (e-mail or id) and
  a count per node for the last 15 minutes. One report per device per minute is kept (the rest
  are dropped quietly), for 30 days. Table `connection_failures` (migration V14).
- **Problem reports** (issue #11): what the Boop app for Windows sends when the person presses
  «Сообщить о проблеме» (in the settings, and next to the problem on the main screen). The list
  (latest 200, filter by e-mail or user id) shows the date, user and device, app and Windows
  versions, the connection and its problem code, the node and the chosen country, and whether there
  is a comment; a report opens with the node's host name and the addresses it resolved to, the
  handshake's age, traffic, the last network check, the comment and the whole text (with the last
  300 lines of the app's log) and a Copy button. The app cuts keys, tokens, configs and key links out
  before sending. API: `POST /v1/diagnostics` (`DiagnosticsReq`, any signed-in device; 256 KB at most,
  413 above; 5 per device per hour, 429 above), `GET /v1/admin/diagnostics?user=` and
  `GET /v1/admin/diagnostics/{id}` (owner only). Kept 30 days (hourly cleanup). Table `diagnostics`
  (migration V16).
- **Network topology**: `#/status` draws clients, cascade entries and exit nodes from `GET /v1/admin/topology` (owner only). Only active servers that are reporting appear on the graph; disabled, maintenance and silent servers stay in a collapsed list. Compact boxes show live users, ping and speed; exit nodes also show the hoster location and monthly outgoing quota when `HOSTKEY_API_KEY` is set. A click opens the details; **User list** opens `#/admin?tab=users&server=<id>` with only the users currently active on that node. The hoster client is optional: without the key, or when the hoster is unreachable, the graph still loads. Answers are kept in memory for `HOSTKEY_CACHE_SECONDS` (60 to 120, default 90). The older server table stays under **Show server list**.
- **Nodes** (status and notes, issue #10): each node's edit form has **In the apps**: a status
  (`ok`; `degraded`: works with problems, the apps pick it last; `blocked`: blocked by some
  networks, "Fastest" skips it but a country picked by hand still connects; `maintenance`: the
  apps don't pick it) and a note for the node's users (up to 200 characters). Above the list,
  **Note for everyone**. The Boop app for Windows shows the note in a banner the person can close
  (the same text does not come back). The node itself keeps working and keeps its devices; the
  server's own pick (an app that asks for no node) puts `ok` first and `blocked` / `maintenance`
  last. API: `PUT /v1/admin/nodes/{id}/status` `{status, notice}`, `PUT /v1/admin/settings/notice`
  `{text}` (owner only); `GET /v1/servers` sends `status`, `notice` per node and `notice` for
  everyone, `GET`/`POST /v1/tunnel` the node's `notice`. All optional: older apps ignore them.
  Columns `servers.status`, `servers.notice` (migration V15); the note for everyone is in `settings`.
- **VLESS nodes** (issue #28): **New node** › **Protocol** › *VLESS+Reality (Xray)* shows the
  node's Xray settings: the address the apps connect to (the cascade's entry), the Reality server
  name (SNI), the Reality **public** key, the short ids, the fingerprint (`firefox`), the Vision
  port (TCP, 443) and the XHTTP port, path and mode (8443, `auto`). An empty port leaves that
  transport out; the apps try Vision first, then XHTTP. The private key is never entered: it stays
  in the node's Xray config. **Country name in the apps** (any node) overrides the Russian name the
  apps show for the country code (`servers.country_name`, migration V17). The protocol can't be
  changed later; the VLESS settings can (Edit). Setting up the machine: docs/SERVER.md, "VLESS
  nodes". API: `POST /v1/admin/nodes` `{…, protocol: "vless", vless: {host, publicKey, shortIds,
  sni, fingerprint, transports: [{type, port, tag, flow, path, mode}]}, countryName}`;
  `PUT /v1/admin/nodes/{id}` takes `vless` and `countryName` too; `GET /v1/admin/nodes` returns them.
- **Locations in the VLESS key** (issue #41, migration V22), in the node form: **Location name**
  (the name in subscriptions and the apps after the flag; empty = the country), **Order in the
  list** (smaller first, then by name), **In subscriptions** (No: the node gets no users' UUIDs,
  is not in subscriptions and not in the apps' VLESS list; for an exit used only by a cascade),
  **Cascade** (None, Entry, Exit). Every user's VLESS key works on every listed active VLESS node;
  switching a node off or hiding it takes everyone off it at once. With `VLESS_BALANCER=1` an
  entry's form has **Balancer** › *Show the Xray settings*: the fragment for the entry's Xray
  config (docs/SERVER.md, "Cascade"); the entry leads subscriptions as "⚡ Авто". API: `NodeReq`
  takes `displayName` ("" clears), `sortOrder`, `inSubscription`, `cascadeRole` ("entry", "exit",
  "" for none), each optional (null = unchanged); `GET /v1/admin/nodes` returns them and
  `vlessBalancer`; `GET /v1/admin/nodes/{id}/balancer` the fragment.
- **E-mail**: SMTP of any provider (Brevo, Mailgun, Postmark, Amazon SES, Gmail, Zoho…), test e-mail.
  The password is stored encrypted.
- **Alerts**: e-mail recipients and Telegram chat ids (the bot's `/myid` shows a chat's id).
- **Test modes**.

Settings saved here are stored in the database and win over `/etc/jaganet/env`.

## Monitoring (`server/.../monitor/`)

Every minute, kept 30 days, page `#/status`:

- **Internet channel**: download / upload speed of the internet interface, load against its capacity
  (`CHANNEL_MBPS`, else what the network card reports), interface errors and drops, ping and packet
  loss to 1.1.1.1 and 8.8.8.8, DNS, traffic this month against the hosting allowance (`HOST_TRAFFIC_LIMIT_GB`).
- **Services**: VPN interface (devices, online now), database, website over HTTPS, certificate, Telegram bot.
- **Resources**: CPU, memory, disk.

The page `#/status` ("Состояние серверов", issue #115) shows the live network topology first, then a
collapsed server list. The list still uses `GET /v1/admin/servers/overview?range=1h|24h|7d|30d&open=<server ids>`
every 15 seconds (owner only): a summary line, a filter (all, problems, not responding, off) and a search
by name, then one row per server, problems first, the main server's own row (its site, database, bot…)
among them. A row has the name (`display_name`, the technical id in
small type, the role: entry, exit, hidden from subscription), one **State** column with the status in
words (`Работает`, `Проблема`, `Не отвечает`, `Отключён (обслуживание)`) and a short reason ("нет отчёта
12 мин", "CPU 95%"), the last report, online users / connections, CPU, memory, disk and traffic for a
day. Color is only a muted accent on problem rows; the status is always written out.

A click on a row opens the server's card: **why this status** (the rule that fired and its numbers; the
rules: no agent report for 3 minutes is "not responding", CPU, memory or places at 90% or the owner's
"unstable" / "blocked" mark is "problem"), the last report in full (agent version, uptime, address,
CPU, memory, disk, network, traffic classes), users per inbound, for cascade nodes the link to entries /
exits, charts of one color for 1 hour to 30 days (gaps in reports are gaps in the line), and the
**event log** with the exact time: went silent, back online (after how long), restart (uptime went
down), maintenance on / off. Events are in `node_events` (V26, kept 30 days): "online" and "restart"
are written when the agent reports, "offline" by the monitor. The main server's card keeps the
monitoring sections below. Disk of a node comes from agent version 3 built after #115 (older agents
show "not reported"). Agent version 5 also sends an optional `latency` block. The open card then shows
**Network latency (RTT)** charts by leg (client to entry, entry to exit, exit to internet) and a
**Latency incidents** feed with the automatic cause. Samples live in `node_latency_samples` and
incidents in `latency_incidents` (V32, kept 30 days). Older agents omit the block and keep reporting
as before. Series: `GET /v1/admin/nodes/{id}/latency?range=1h|6h|24h|7d|30d`. Incidents:
`GET /v1/admin/latency/incidents`.

**Maintenance** (`servers.maintenance`, V26): the button on the card, or
`PUT /v1/admin/nodes/{id}/maintenance` `{maintenance: true|false}` (owner only), marks a node that is
expected to be silent (for example a hidden spare with a stopped agent). It is shown as
`Отключён (обслуживание)` and does not raise the "No contact with …" alert. Hidden-from-subscription
nodes without the flag are watched as usual. Alerts name nodes by `display_name` and add the reason
("Berlin (No report for 12 min)").

An alert opens when a problem lasts a few minutes (2 for the VPN and database, 3 for ping, 5 for
channel load…), is sent once by e-mail and Telegram, repeated every 6 hours while critical, and a
"Fixed" message follows when it is over.

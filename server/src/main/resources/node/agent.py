#!/usr/bin/env python3
"""Boop node agent.

Keeps the node's users equal to the main server's list (a long poll wakes it at once when a
device is added or removed) and reports their counters and machine health every minute.
Settings come from /etc/jaganet-node/env, written by the install script. Standard library only.

Two modes, by PROTOCOL in the env file:
 - amneziawg / wireguard: peers of the VPN interface (IFACE) through its tool (TOOL: awg / wg).
 - vless: users of Xray's VLESS inbounds (XRAY_INBOUNDS, comma-separated tags, optionally
   tag:flow) through Xray's API (`xray api adu / rmu / inbounduser / statsquery`, XRAY_API,
   default 127.0.0.1:10085). The user's id and email are both its UUID from the main server.
   Users added through the API are gone after Xray restarts, so the agent compares Xray's users
   with the list after every poll (at least every 25 seconds) and puts back what is missing.
   It never restarts Xray and never edits its config.

Version 2 (issue #39) also reports where clients connect from, for the admin panel: the peer's
endpoint IP (AmneziaWG / WireGuard) and, for VLESS, the users' online IPs from Xray's online stats
(`xray api statsonlineiplist -all`, or per user on Xray builds without -all). Xray keeps those only
with "statsUserOnline": true in its policy levels; without it the list is simply empty. A panel from
before version 2 ignores the extra fields, and the panel accepts reports without them.

Version 3 (status page): on a cascade entry that balances over exit nodes (the panel names the
balancer in the peer list, or XRAY_BALANCER in the env file), the report also says which exit the
balancer selects now (`xray api bi -json <tag>`, plain text on builds without -json). Xray answers
only with "RoutingService" in its api services; without it the report simply goes without it.

Version 4 (concurrent IP cap): the peer list may include ipLimitMode and ipBlocks. In enforce mode
the agent drops those source IPs on the Xray inbound ports only, in a dedicated iptables chain
(BOOP-IP-LIMIT). It never edits Xray's config, never restarts Xray, and does not touch other
chains (docker, nginx, AmneziaWG). Observe and off flush that chain. Older panels omit the fields
and the agent stays idle.

Version 5 (latency): a background thread samples local kernel and socket metrics every few
seconds (LATENCY_INTERVAL, default 10) and the minute report carries an optional `latency` block.
Sampling uses `ss -tin`, /proc counters, `tc -s qdisc` and at most one TCP-connect probe per
configured target per interval. Missing tools or files leave that part empty; the rest of the
report is unchanged. Older panels ignore the extra block.

Version 6 (sticky exits): a cascade entry may receive `exitRouting` on the peer list. Sticky
routing is off unless XRAY_STICKY_ROUTING=1, and then only for XRAY_STICKY_INBOUNDS. The agent
applies it when the revision changes or the configured Xray process has restarted, by replacing
routing rules through `xray api adrules` (no Xray restart). Static rules and rules of other
inbounds stay in place; sticky rules are inserted immediately before the catch-all balancer rule.
On any validation or API error the previous routing is left intact. The report carries the
applied `routingRevision` and the balancer's available outbound tags. Older panels omit the
fields and the agent stays idle. Concurrent IP limits stay off unless XRAY_IP_LIMIT=1.
"""
import json
import math
import os
import re
import socket
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

AGENT_VERSION = "6"
USER_AGENT = "BoopNodeAgent/" + AGENT_VERSION


def load_env(path):
    env = {}
    with open(path) as f:
        for line in f:
            if "=" in line and not line.startswith("#"):
                k, v = line.strip().split("=", 1)
                env[k] = v
    return env


ENV = load_env(os.environ.get("JAGANET_NODE_ENV", "/etc/jaganet-node/env"))
URL, TOKEN = ENV["JAGANET_URL"].rstrip("/"), ENV["NODE_TOKEN"]
PROTOCOL = ENV.get("PROTOCOL", "amneziawg")
IFACE, TOOL, WAN_IF = ENV.get("IFACE", ""), ENV.get("TOOL", ""), ENV.get("WAN_IF", "")
CLASSES_FILE = ENV.get("CLASSES_FILE", "/run/boop/traffic.json")
LIMITS_FILE = ENV.get("LIMITS_FILE", "/run/boop/limits.json")
XRAY = ENV.get("XRAY_BIN", "xray")
XRAY_API = ENV.get("XRAY_API", "127.0.0.1:10085")
XRAY_INBOUNDS = ENV.get("XRAY_INBOUNDS", "vision,xhttp")
XRAY_CONFIG = ENV.get("XRAY_CONFIG", "/usr/local/etc/xray/config.json")
XRAY_SERVICE = ENV.get("XRAY_SERVICE", "xray")
XRAY_STICKY_ROUTING = ENV.get("XRAY_STICKY_ROUTING", "0").strip().lower() in ("1", "on", "true")
XRAY_STICKY_INBOUNDS = [t.strip() for t in ENV.get("XRAY_STICKY_INBOUNDS", "").split(",") if t.strip()]
XRAY_STICKY_TARGET_BALANCER = ENV.get("XRAY_STICKY_TARGET_BALANCER", "").strip()
XRAY_IP_LIMIT = ENV.get("XRAY_IP_LIMIT", "0").strip().lower() in ("1", "on", "true")
VLESS = PROTOCOL == "vless"
IP_LIMIT_CHAIN = "BOOP-IP-LIMIT"
UUID = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")


def log(msg):
    print(msg, flush=True)


def api(method, path, body=None, timeout=15):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(URL + path, data=data, method=method,
                                 headers={"Content-Type": "application/json", "Authorization": "Bearer " + TOKEN,
                                          "User-Agent": USER_AGENT})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return json.loads(r.read().decode() or "{}")


# ---------- AmneziaWG / WireGuard ----------

def dump():
    """Peers on the interface: key -> (allowed ips, rx, tx, last handshake, endpoint ip or None)."""
    out = subprocess.run([TOOL, "show", IFACE, "dump"], capture_output=True, text=True, check=True).stdout
    peers = {}
    for line in out.strip().splitlines()[1:]:
        f = line.split("\t")
        if len(f) >= 8:
            peers[f[0]] = (f[3], int(f[5]), int(f[6]), int(f[4]), endpoint_ip(f[2]))
    return peers


def endpoint_ip(endpoint):
    """`1.2.3.4:51820` or `[2001:db8::1]:51820` -> the address; None for `(none)`."""
    e = (endpoint or "").strip()
    if not e or e == "(none)":
        return None
    if e.startswith("["):
        return e[1:].split("]", 1)[0] or None
    if e.count(":") == 1:
        return e.split(":", 1)[0] or None
    return e


def apply(wanted):
    desired = {p["publicKey"]: p["address"] + "/32" for p in wanted}
    current = dump()
    removed = added = 0
    for key in current.keys() - desired.keys():
        subprocess.run([TOOL, "set", IFACE, "peer", key, "remove"], check=True)
        removed += 1
    for key, ips in desired.items():
        if key not in current or current[key][0] != ips:
            subprocess.run([TOOL, "set", IFACE, "peer", key, "allowed-ips", ips], check=True)
            added += 1
    if removed or added:
        log("peers: %d now, %d added or changed, %d removed" % (len(desired), added, removed))


def write_limits(limit):
    """The free plan's speed limit for traffic.py, which applies it."""
    os.makedirs(os.path.dirname(LIMITS_FILE), mode=0o755, exist_ok=True)
    tmp = LIMITS_FILE + ".tmp"
    with open(tmp, "w") as f:
        json.dump(limit or {"mbps": 0, "addresses": []}, f)
    os.chmod(tmp, 0o644)
    os.replace(tmp, LIMITS_FILE)


# ---------- VLESS (Xray API) ----------

class XrayError(Exception):
    pass


def xray(command, *args):
    """Runs `xray api <command> --server=XRAY_API <args>`; its output, or XrayError."""
    try:
        r = subprocess.run([XRAY, "api", command, "--server=" + XRAY_API] + list(args),
                           capture_output=True, text=True, timeout=30)
    except (OSError, subprocess.TimeoutExpired) as e:
        raise XrayError("xray api %s: %s" % (command, e))
    if r.returncode != 0:
        raise XrayError("xray api %s: %s" % (command, (r.stderr or r.stdout).strip()[:300]))
    return r.stdout


def inbound_specs(hints=None):
    """XRAY_INBOUNDS as [(tag, flow)]. A flow after a colon wins; else the panel's, else none."""
    hints = hints or {}
    specs = []
    for item in XRAY_INBOUNDS.split(","):
        item = item.strip()
        if not item:
            continue
        tag, _, flow = item.partition(":")
        specs.append((tag.strip(), flow.strip() if flow else hints.get(tag.strip(), "")))
    return specs


def xray_users(tag):
    """Emails of the inbound's users (`xray api inbounduser` prints {} when there are none)."""
    out = xray("inbounduser", "-tag=" + tag).strip()
    doc = json.loads(out) if out else {}
    return {u.get("email", "") for u in doc.get("users", []) if u.get("email")}


def xray_add(tag, flow, uuids):
    """Adds users to one inbound with `xray api adu`. adu exits 0 even when a user fails, so the count is read back."""
    if not uuids:
        return 0
    clients = [{"id": u, "email": u, "flow": flow} if flow else {"id": u, "email": u} for u in uuids]
    # adu builds a whole inbound from the file, so it needs a port; only tag and users are used.
    doc = {"inbounds": [{"tag": tag, "port": 1, "protocol": "vless", "settings": {"decryption": "none", "clients": clients}}]}
    fd, path = tempfile.mkstemp(prefix="boop-adu-", suffix=".json")
    try:
        with os.fdopen(fd, "w") as f:
            json.dump(doc, f)
        out = xray("adu", path)
    finally:
        os.unlink(path)
    m = re.search(r"Added (\d+) user", out)
    return int(m.group(1)) if m else 0


def xray_remove(tag, emails):
    """Removes users from one inbound with `xray api rmu`."""
    removed = 0
    emails = list(emails)
    for i in range(0, len(emails), 100):
        out = xray("rmu", "-tag=" + tag, *emails[i:i + 100])
        m = re.search(r"Removed (\d+) user", out)
        removed += int(m.group(1)) if m else 0
    return removed


def apply_vless(wanted, inbounds=None):
    """Makes every VLESS inbound's users equal to the main server's list (only UUIDs are accepted)."""
    hints = {i.get("tag"): i.get("flow", "") for i in (inbounds or [])}
    desired = {p["publicKey"].lower() for p in wanted if UUID.match(p["publicKey"].lower())}
    added = removed = 0
    for tag, flow in inbound_specs(hints):
        current = xray_users(tag)
        # Only users this agent manages (UUID emails) are removed; anything else in the config stays.
        gone = sorted(e for e in current - desired if UUID.match(e))
        if gone:
            removed += xray_remove(tag, gone)
        missing = sorted(desired - current)
        for i in range(0, len(missing), 200):
            added += xray_add(tag, flow, missing[i:i + 200])
    if added or removed:
        log("xray users: %d now, %d added, %d removed (inbounds %s)" % (len(desired), added, removed, XRAY_INBOUNDS))
    return added, removed


def xray_traffic():
    """Cumulative bytes per user email from `xray api statsquery`: email -> [uplink, downlink].
    Counters with no traffic yet have no "value"; one "stat" may come as an object, not a list."""
    out = xray("statsquery", "-pattern", "user>>>").strip()
    doc = json.loads(out) if out else {}
    stats = doc.get("stat", [])
    if isinstance(stats, dict):
        stats = [stats]
    users = {}
    for s in stats:
        parts = s.get("name", "").split(">>>")
        if len(parts) != 4 or parts[0] != "user" or parts[2] != "traffic":
            continue
        u = users.setdefault(parts[1], [0, 0])
        u[0 if parts[3] == "uplink" else 1] = int(s.get("value", 0))
    return users


class OnlineIps:
    """Users' online IPs from Xray: email -> {ip: last seen, epoch seconds}.

    `statsonlineiplist -all` (one call, newer Xray); on builds without -all, the online users
    (`statsgetallonlineusers`) and then `statsonlineiplist -email` for each of them. Never fails the
    report: when neither works (old Xray, API without the stats service) it says so once and returns {}.
    """

    def __init__(self):
        self.mode = "all"
        self.warned = False

    def fetch(self):
        try:
            if self.mode == "all":
                try:
                    return self._all()
                except XrayError:
                    self.mode = "each"
            return self._each()
        except (XrayError, ValueError) as e:
            if not self.warned:
                log("online IPs are not available from Xray (%s); reports go without them" % e)
                self.warned = True
            return {}

    def _all(self):
        out = xray("statsonlineiplist", "-all").strip()
        doc = json.loads(out) if out else {}
        users = {}
        for u in doc.get("users", []) or []:
            email = u.get("email", "")
            ips = {}
            for entry in u.get("ips", []) or []:
                ip = entry.get("ip")
                seen = int(entry.get("lastSeen", entry.get("last_seen", 0)) or 0)
                if ip and seen > 0:
                    ips[ip] = seen
            if email and ips:
                users[email] = ips
        return users

    def _each(self):
        out = xray("statsgetallonlineusers").strip()
        doc = json.loads(out) if out else {}
        users = {}
        for name in doc.get("users", []) or []:
            # "user>>>EMAIL>>>online"
            parts = name.split(">>>")
            email = parts[1] if len(parts) == 3 and parts[0] == "user" else name
            if not UUID.match(email):
                continue
            try:
                one = xray("statsonlineiplist", "-email", email).strip()
            except XrayError:
                continue
            ips = {ip: int(seen) for ip, seen in ((json.loads(one) if one else {}).get("ips", {}) or {}).items() if int(seen) > 0}
            if ips:
                users[email] = ips
        return users


ONLINE_IPS = OnlineIps()


class Balancer:
    """What a cascade entry's Xray balancer selects now, from `xray api bi` (RoutingService).

    The tag comes from the panel's peer list ("balancer") or XRAY_BALANCER. `-json` gives
    {"balancer": {"override": {"target": ...}, "principleTarget": {"tag": [...]}}}; builds without it
    print "- Selects:" and numbered tags. Never fails the report: on any error it says so once and
    the report goes without it.
    """

    SELECT_ROW = re.compile(r"^\s+\d+\s+(\S+)\s*$")

    def __init__(self, tag=""):
        self.tag = tag
        self.json = True
        self.warned = False

    def fetch(self):
        if not self.tag:
            return None
        try:
            if self.json:
                try:
                    return self._parse_json(xray("bi", "-json", self.tag))
                except (XrayError, ValueError):
                    self.json = False
            return self._parse_text(xray("bi", self.tag))
        except XrayError as e:
            if not self.warned:
                log("balancer state is not available from Xray (%s); reports go without it" % e)
                self.warned = True
            return None

    def _parse_json(self, out):
        doc = json.loads(out.strip() or "{}")
        b = doc.get("balancer", {}) or {}
        selected = [t for t in ((b.get("principleTarget") or {}).get("tag") or []) if isinstance(t, str) and t]
        override = (b.get("override") or {}).get("target") or None
        out = {"tag": self.tag, "selected": selected, "override": override}
        if isinstance(b.get("connections"), dict):
            out["connections"] = b["connections"]
        exits = balancer_outbound_tags()
        if exits:
            out["exits"] = exits
            out["selector"] = exits
        return out

    def _parse_text(self, out):
        selected, override, section = [], None, None
        for line in out.splitlines():
            if "Selecting Override" in line:
                section = "override"
            elif "Selects" in line:
                section = "selects"
            else:
                m = self.SELECT_ROW.match(line)
                if m and section == "selects":
                    selected.append(m.group(1))
                elif m and section == "override":
                    override = m.group(1)
        out = {"tag": self.tag, "selected": selected, "override": override}
        exits = balancer_outbound_tags()
        if exits:
            out["exits"] = exits
            out["selector"] = exits
        return out


RESERVED_OUTBOUNDS = {"direct", "block", "boop-block", "api"}


def target_balancer_tag():
    """The one balancer whose selector is the exit pool. Never a union of every balancer."""
    return XRAY_STICKY_TARGET_BALANCER or ENV.get("XRAY_BALANCER", "").strip() or BALANCER.tag or "boop-exits"


def balancer_outbound_tags():
    """Outbound tags of the target balancer only, resolved against config.json outbounds."""
    config = load_xray_config()
    if not config:
        return []
    want = target_balancer_tag()
    selector = []
    routing = config.get("routing") or {}
    for b in routing.get("balancers") or []:
        if isinstance(b, dict) and b.get("tag") == want:
            selector.extend([s for s in (b.get("selector") or []) if isinstance(s, str) and s])
            break
    if not selector:
        return []
    tags = []
    for ob in config.get("outbounds") or []:
        tag = (ob or {}).get("tag") if isinstance(ob, dict) else None
        if not tag or tag in RESERVED_OUTBOUNDS:
            continue
        if any(tag == s or tag.startswith(s) for s in selector):
            tags.append(tag)
    return tags


BALANCER = Balancer(ENV.get("XRAY_BALANCER", ""))


class Activity:
    """When each user last moved bytes: Xray has no handshakes, so a growing counter stands in for one."""

    def __init__(self):
        self.prev, self.seen = {}, {}

    def update(self, traffic, now):
        for email, (up, down) in traffic.items():
            total = up + down
            before = self.prev.get(email)
            if before is not None and total != before:
                self.seen[email] = int(now)
            self.prev[email] = total
        return self.seen


ACTIVITY = Activity()


def vless_peers(now=None):
    """The report's peers: rx = uplink (sent by the user), tx = downlink, as for AmneziaWG."""
    traffic = xray_traffic()
    seen = ACTIVITY.update(traffic, now or time.time())
    online = ONLINE_IPS.fetch()
    peers = []
    for e, v in sorted(traffic.items()):
        if not UUID.match(e):
            continue
        p = {"publicKey": e, "rx": v[0], "tx": v[1], "lastHandshake": seen.get(e, 0), "torrentRx": 0, "torrentTx": 0}
        if online.get(e):
            p["ips"] = online[e]
        peers.append(p)
    return peers



# ---------- concurrent IP cap (version 4) ----------

_IP4 = re.compile(r"^(?:\d{1,3}\.){3}\d{1,3}$")


def _valid_ip(ip):
    s = (ip or "").strip()
    if not s or s.startswith("-"):
        return False
    if ":" in s:
        return bool(re.match(r"^[0-9a-fA-F:.]{2,45}$", s))
    return bool(_IP4.match(s)) and all(0 <= int(p) <= 255 for p in s.split("."))


def xray_tcp_ports(path=None):
    """TCP listen ports of VLESS inbounds in the live Xray config. Never reads backup files."""
    path = path or XRAY_CONFIG
    try:
        with open(path) as f:
            doc = json.load(f)
    except (OSError, ValueError):
        return []
    ports = []
    for ib in doc.get("inbounds") or []:
        if ib.get("protocol") != "vless":
            continue
        port = ib.get("port")
        if isinstance(port, int) and 1 <= port <= 65535:
            ports.append(port)
    return sorted(set(ports))


class IpBlocks:
    """Applies the panel's refused source IPs on Xray ports, in chain BOOP-IP-LIMIT only."""

    def __init__(self, run=None):
        self.run = run or subprocess.run
        self.warned = False

    def _ipt(self, args, ipv6=False):
        bin = "ip6tables" if ipv6 else "iptables"
        try:
            r = self.run([bin] + args, capture_output=True, text=True, timeout=8)
        except (OSError, subprocess.TimeoutExpired) as e:
            if not self.warned:
                log("IP limit iptables is not available (%s); blocks are not applied" % e)
                self.warned = True
            return None
        return r

    def _has_chain(self, ipv6=False):
        r = self._ipt(["-n", "-L", IP_LIMIT_CHAIN], ipv6)
        return r is not None and r.returncode == 0

    def _ensure_chain(self, ipv6=False):
        if not self._has_chain(ipv6):
            r = self._ipt(["-N", IP_LIMIT_CHAIN], ipv6)
            if r is None or r.returncode != 0:
                return False
        return True

    def _jump_args(self, port):
        return ["-p", "tcp", "--dport", str(port), "-j", IP_LIMIT_CHAIN]

    def _has_jump(self, port, ipv6=False):
        r = self._ipt(["-C", "INPUT"] + self._jump_args(port), ipv6)
        return r is not None and r.returncode == 0

    def _ensure_jump(self, port, ipv6=False):
        if not self._has_jump(port, ipv6):
            r = self._ipt(["-I", "INPUT"] + self._jump_args(port), ipv6)
            return r is not None and r.returncode == 0
        return True

    def _drop_jumps(self, ports, ipv6=False):
        for port in ports or []:
            while self._has_jump(port, ipv6):
                if self._ipt(["-D", "INPUT"] + self._jump_args(port), ipv6) is None:
                    break

    def clear(self, ports=None):
        ports = ports if ports is not None else xray_tcp_ports()
        for ipv6 in (False, True):
            self._drop_jumps(ports, ipv6)
            if self._has_chain(ipv6):
                self._ipt(["-F", IP_LIMIT_CHAIN], ipv6)
                self._ipt(["-X", IP_LIMIT_CHAIN], ipv6)

    def apply(self, mode, blocks, ports=None):
        ports = ports if ports is not None else xray_tcp_ports()
        blocks = [b.strip() for b in (blocks or []) if _valid_ip(b)]
        if mode != "enforce" or not ports:
            self.clear(ports)
            return
        v4 = [b for b in blocks if ":" not in b]
        v6 = [b for b in blocks if ":" in b]
        for ipv6, ips in ((False, v4), (True, v6)):
            if ipv6 and not ips:
                # Still ensure v4 path; drop stale v6 jumps/chain when unused
                self._drop_jumps(ports, True)
                if self._has_chain(True):
                    self._ipt(["-F", IP_LIMIT_CHAIN], True)
                    self._ipt(["-X", IP_LIMIT_CHAIN], True)
                continue
            if not self._ensure_chain(ipv6):
                return
            self._ipt(["-F", IP_LIMIT_CHAIN], ipv6)
            for ip in ips:
                r = self._ipt(["-A", IP_LIMIT_CHAIN, "-s", ip, "-j", "DROP"], ipv6)
                if r is None or r.returncode != 0:
                    if not self.warned:
                        log("IP limit could not add a drop rule; blocks may be incomplete")
                        self.warned = True
            for port in ports:
                self._ensure_jump(port, ipv6)


IP_BLOCKS = IpBlocks()


# ---------- latency sampling (version 5) ----------

def _env_num(name, default, cast=float):
    try:
        return cast(ENV.get(name, str(default)) or default)
    except (TypeError, ValueError):
        return default


LATENCY_INTERVAL = max(5, int(_env_num("LATENCY_INTERVAL", 10, int)))
LATENCY_PROBE_TIMEOUT = max(0.2, float(_env_num("LATENCY_PROBE_TIMEOUT", 2.0)))
LATENCY_HIGH_RTT_MS = 300.0
_RTT = re.compile(r"\brtt:([0-9]+(?:\.[0-9]+)?)/")
_PEER_SHARE_MIN = 0.01


def percentile(values, p):
    """Nearest-rank percentile of a non-empty list; None when there is nothing to rank."""
    if not values:
        return None
    xs = sorted(values)
    if len(xs) == 1:
        return float(xs[0])
    k = (len(xs) - 1) * (p / 100.0)
    lo, hi = int(math.floor(k)), int(math.ceil(k))
    if lo == hi:
        return float(xs[lo])
    return float(xs[lo] + (xs[hi] - xs[lo]) * (k - lo))


def rtt_summary(values):
    """p50 / p90 / p99 / max, sample count and how many samples sit above 300 ms."""
    if not values:
        return {"p50Ms": None, "p90Ms": None, "p99Ms": None, "maxMs": None, "sampleCount": 0, "highRttCount": 0}
    return {
        "p50Ms": round(percentile(values, 50), 2),
        "p90Ms": round(percentile(values, 90), 2),
        "p99Ms": round(percentile(values, 99), 2),
        "maxMs": round(max(values), 2),
        "sampleCount": len(values),
        "highRttCount": sum(1 for v in values if v > LATENCY_HIGH_RTT_MS),
    }


def split_host_port(addr):
    """`1.2.3.4:443`, `[2001:db8::1]:443` or `*:443` -> (host, port) or None."""
    s = (addr or "").strip()
    if not s or s.endswith(":*"):
        return None
    if s.startswith("["):
        host, _, rest = s[1:].partition("]")
        if not rest.startswith(":"):
            return None
        try:
            return host, int(rest[1:])
        except ValueError:
            return None
    if s.count(":") == 1:
        host, _, port = s.partition(":")
        try:
            return host, int(port)
        except ValueError:
            return None
    if s.count(":") > 1:
        host, _, port = s.rpartition(":")
        try:
            return host, int(port)
        except ValueError:
            return None
    return None


def parse_ss_tin(text):
    """Sockets from `ss -tin`: [{state, local, peer, rttMs}]. The info line after a socket holds rtt:X/Y."""
    sockets, current = [], None
    for raw in (text or "").splitlines():
        line = raw.rstrip()
        if not line:
            continue
        if line[0] in " \t":
            if current is not None:
                m = _RTT.search(line)
                if m:
                    current["rttMs"] = float(m.group(1))
            continue
        parts = line.split()
        if not parts or parts[0] in ("State", "Netid", "Recv-Q"):
            current = None
            continue
        # `ss -tin` columns: State Recv-Q Send-Q Local Peer, or Netid State ...
        if parts[0] in ("tcp", "tcp6", "udp", "u_str"):
            if len(parts) < 6:
                current = None
                continue
            state, local, peer = parts[1], parts[4], parts[5]
        else:
            if len(parts) < 5:
                current = None
                continue
            state, local, peer = parts[0], parts[3], parts[4]
        current = {"state": state, "local": split_host_port(local), "peer": split_host_port(peer), "rttMs": None}
        sockets.append(current)
    return sockets


def parse_snmp_tcp(text):
    """TcpRetransSegs and TcpOutSegs from /proc/net/snmp; missing keys stay out."""
    header = values = None
    for line in (text or "").splitlines():
        if line.startswith("Tcp:"):
            cols = line.split()
            if header is None:
                header = cols[1:]
            else:
                values = cols[1:]
    if not header or not values or len(header) != len(values):
        return {}
    row = dict(zip(header, values))
    out = {}
    for key in ("RetransSegs", "OutSegs", "InSegs"):
        if key in row:
            try:
                out[key] = int(row[key])
            except ValueError:
                pass
    return out


def parse_netstat_tcp(text):
    """TCPTimeouts and TCPLostRetransmit from /proc/net/netstat."""
    header = values = None
    for line in (text or "").splitlines():
        if line.startswith("TcpExt:"):
            cols = line.split()
            if header is None:
                header = cols[1:]
            else:
                values = cols[1:]
    if not header or not values or len(header) != len(values):
        return {}
    row = dict(zip(header, values))
    out = {}
    for key in ("TCPTimeouts", "TCPLostRetransmit"):
        if key in row:
            try:
                out[key] = int(row[key])
            except ValueError:
                pass
    return out


def parse_proc_stat(text):
    """CPU jiffies from the first `cpu` line of /proc/stat: user, nice, system, idle, iowait, irq, softirq, steal."""
    for line in (text or "").splitlines():
        if line.startswith("cpu "):
            parts = line.split()
            nums = []
            for x in parts[1:9]:
                try:
                    nums.append(int(x))
                except ValueError:
                    nums.append(0)
            while len(nums) < 8:
                nums.append(0)
            names = ("user", "nice", "system", "idle", "iowait", "irq", "softirq", "steal")
            return dict(zip(names, nums))
    return {}


def parse_tc_qdisc(text):
    """Sum of dropped, overlimits and backlog packets from `tc -s qdisc`."""
    drops = overlimits = backlog = 0
    found = False
    for line in (text or "").splitlines():
        m = re.search(r"dropped\s+(\d+).*overlimits\s+(\d+)", line)
        if m:
            drops += int(m.group(1))
            overlimits += int(m.group(2))
            found = True
        m = re.search(r"backlog\s+\S+\s+(\d+)p", line)
        if m:
            backlog += int(m.group(1))
            found = True
    return {"drops": drops, "overlimits": overlimits, "backlog": backlog} if found else {}


def parse_softnet(text):
    """Sum of dropped and squeezed columns of /proc/net/softnet_stat (hex)."""
    dropped = squeezed = 0
    any_line = False
    for line in (text or "").splitlines():
        cols = line.split()
        if len(cols) < 3:
            continue
        try:
            dropped += int(cols[1], 16)
            squeezed += int(cols[2], 16)
            any_line = True
        except ValueError:
            continue
    return {"dropped": dropped, "squeezed": squeezed} if any_line else {}


def parse_loadavg(text):
    try:
        return float((text or "").split()[0])
    except (ValueError, IndexError):
        return None


def parse_iface_counters(text, iface):
    """rx/tx bytes, drops and errors of one interface from /proc/net/dev."""
    if not iface:
        return {}
    for line in (text or "").splitlines()[2:]:
        if ":" not in line:
            continue
        name, rest = line.split(":", 1)
        if name.strip() != iface:
            continue
        d = rest.split()
        if len(d) < 12:
            return {}
        return {"rxBytes": int(d[0]), "rxErrs": int(d[2]), "rxDrop": int(d[3]),
                "txBytes": int(d[8]), "txErrs": int(d[10]), "txDrop": int(d[11])}
    return {}


def read_text(path):
    try:
        with open(path) as f:
            return f.read()
    except OSError:
        return None


def run_cmd(args, timeout=4):
    try:
        r = subprocess.run(args, capture_output=True, text=True, timeout=timeout)
    except (OSError, subprocess.TimeoutExpired):
        return None
    if r.returncode != 0:
        return None
    return r.stdout


def csv_items(value):
    return [x.strip() for x in (value or "").split(",") if x.strip()]


def parse_target(item):
    """`host:port` or `[v6]:port`; default port 443."""
    s = (item or "").strip()
    if not s:
        return None
    parsed = split_host_port(s if (s.startswith("[") or s.count(":") == 1 or (s.count(":") > 1 and s.rpartition(":")[2].isdigit())) else s + ":443")
    if parsed:
        return parsed
    return s, 443


def inbound_ports():
    env_ports = []
    for item in csv_items(ENV.get("LATENCY_INBOUND_PORTS", "")):
        try:
            p = int(item)
        except ValueError:
            continue
        if 1 <= p <= 65535:
            env_ports.append(p)
    if env_ports:
        return sorted(set(env_ports))
    if VLESS:
        return xray_tcp_ports()
    return []


def exit_targets():
    """Configured relay / exit targets as (label, host, port)."""
    found = []
    for item in csv_items(ENV.get("LATENCY_EXIT_TARGETS", "")):
        parsed = parse_target(item)
        if parsed:
            found.append((item, parsed[0], parsed[1]))
    if found:
        return found
    path = XRAY_CONFIG if VLESS else ""
    if not path:
        return []
    try:
        with open(path) as f:
            doc = json.load(f)
    except (OSError, ValueError):
        return []
    for ob in doc.get("outbounds") or []:
        tag = str(ob.get("tag") or "")
        settings = ob.get("settings") or {}
        vnext = settings.get("vnext") or settings.get("servers") or []
        if isinstance(vnext, dict):
            vnext = [vnext]
        for dest in vnext:
            host = dest.get("address") or dest.get("host")
            port = dest.get("port")
            if host and isinstance(port, int) and 1 <= port <= 65535:
                label = tag or ("%s:%s" % (host, port))
                found.append((label, host, port))
    # Unique by host:port, keep first label.
    seen, out = set(), []
    for label, host, port in found:
        key = (host, port)
        if key in seen:
            continue
        seen.add(key)
        out.append((label, host, port))
    return out


def internet_targets():
    items = csv_items(ENV.get("LATENCY_INTERNET_TARGETS", "1.1.1.1:443,8.8.8.8:443"))
    out = []
    for item in items[:2]:
        parsed = parse_target(item)
        if parsed:
            out.append((item, parsed[0], parsed[1]))
    return out


def tcp_connect_rtt(host, port, timeout=None):
    """One TCP handshake; milliseconds, or None on failure. Closes at once."""
    timeout = LATENCY_PROBE_TIMEOUT if timeout is None else timeout
    t0 = time.monotonic()
    sock = None
    try:
        sock = socket.create_connection((host, int(port)), timeout=timeout)
        return (time.monotonic() - t0) * 1000.0
    except OSError:
        return None
    finally:
        if sock is not None:
            try:
                sock.close()
            except OSError:
                pass


def cpu_share(prev, now, key):
    if not prev or not now:
        return None
    total_now, total_prev = sum(now.values()), sum(prev.values())
    dt = total_now - total_prev
    if dt <= 0:
        return None
    return max(0.0, min(100.0, 100.0 * (now.get(key, 0) - prev.get(key, 0)) / dt))


def nproc():
    try:
        n = os.cpu_count() or 1
    except Exception:
        n = 1
    return max(1, n)


def proxy_uptime():
    """Seconds the local proxy process has been running, or None."""
    names = ("xray",) if VLESS else (TOOL, "amneziawg-go", "wireguard-go")
    proc = "/proc"
    try:
        pids = os.listdir(proc)
    except OSError:
        return None
    best = None
    for pid in pids:
        if not pid.isdigit():
            continue
        comm = read_text(os.path.join(proc, pid, "comm"))
        if not comm or comm.strip() not in names:
            continue
        stat = read_text(os.path.join(proc, pid, "stat"))
        up = read_text("/proc/uptime")
        if not stat or not up:
            continue
        try:
            start_ticks = int(stat.rsplit(")", 1)[1].split()[19])
            hz = os.sysconf("SC_CLK_TCK")
            host = float(up.split()[0])
            started = host - (start_ticks / float(hz))
            if started >= 0 and (best is None or started < best):
                best = started
        except (ValueError, IndexError, OSError):
            continue
    return int(best) if best is not None else None


def outbound_byte_deltas(prev):
    """Per-tag outbound bytes from Xray stats, and the new cumulative map."""
    if not VLESS:
        return {}, prev or {}
    try:
        out = xray("statsquery", "-pattern", "outbound>>>").strip()
        doc = json.loads(out) if out else {}
    except (XrayError, ValueError):
        return {}, prev or {}
    stats = doc.get("stat", [])
    if isinstance(stats, dict):
        stats = [stats]
    now = {}
    for s in stats:
        parts = str(s.get("name", "")).split(">>>")
        if len(parts) != 4 or parts[0] != "outbound" or parts[2] != "traffic":
            continue
        tag = parts[1]
        now.setdefault(tag, 0)
        now[tag] += int(s.get("value", 0) or 0)
    deltas = {}
    if prev:
        for tag, val in now.items():
            before = prev.get(tag)
            deltas[tag] = val - before if before is not None and val >= before else val
    return deltas, now


def top_peer_share(peers):
    """Largest peer's share of bytes in this report, using the existing peer identifier."""
    totals = []
    for p in peers or []:
        ident = p.get("publicKey")
        if not ident:
            continue
        totals.append((ident, int(p.get("rx") or 0) + int(p.get("tx") or 0)))
    grand = sum(v for _, v in totals)
    if grand <= 0 or not totals:
        return None
    ident, val = max(totals, key=lambda x: x[1])
    share = val / float(grand)
    if share < _PEER_SHARE_MIN:
        return None
    return {"id": ident, "share": round(share, 4)}


class LatencySampler:
    """Collects lightweight samples and folds them into one block per minute report."""

    def __init__(self):
        self.lock = threading.Lock()
        self.legs = {}  # (leg, target) -> list of rtt samples in the current window
        self.syn_sent = {}
        self.probe_fail = {}
        self.probe_ok = {}
        self.prev_tcp = None
        self.prev_ext = None
        self.prev_cpu = None
        self.prev_iface = None
        self.prev_soft = None
        self.prev_qdisc = None
        self.prev_out = {}
        self.window = self._empty_window()
        self.last_host_uptime = None
        self.last_proxy_uptime = None

    def _empty_window(self):
        return {
            "retransPct": None, "tcpTimeouts": 0, "tcpLostRetransmit": 0,
            "bpsRx": None, "bpsTx": None, "ifaceDrops": 0, "ifaceErrors": 0,
            "qdiscDrops": 0, "qdiscBacklog": 0, "qdiscOverlimits": 0,
            "cpuStealPct": None, "cpuSoftirqPct": None, "cpuIowaitPct": None,
            "loadPerCore": None, "softnetDropped": 0, "softnetSqueezed": 0,
            "samples": 0,
        }

    def sample(self):
        ss_text = run_cmd(["ss", "-tin"])
        sockets = parse_ss_tin(ss_text) if ss_text else []
        ports = set(inbound_ports())
        exits = exit_targets()
        exit_keys = {(h, p) for _, h, p in exits}
        client_rtts, exit_rtts = [], {label: [] for label, _, _ in exits}
        syn = {label: 0 for label, _, _ in exits}
        for s in sockets:
            local, peer, state, rtt = s.get("local"), s.get("peer"), s.get("state"), s.get("rttMs")
            if local and local[0] not in ("*", "0.0.0.0", "::") and local[1] in ports and state == "ESTAB" and rtt is not None:
                client_rtts.append(rtt)
            if peer and peer[0] not in ("*",) and (peer[0], peer[1]) in exit_keys:
                label = next(lb for lb, h, p in exits if (h, p) == (peer[0], peer[1]))
                if state == "SYN-SENT":
                    syn[label] = syn.get(label, 0) + 1
                elif state == "ESTAB" and rtt is not None:
                    exit_rtts.setdefault(label, []).append(rtt)

        probes_exit = {}
        for label, host, port in exits:
            rtt = tcp_connect_rtt(host, port)
            probes_exit[label] = rtt
        probes_inet = {}
        for label, host, port in internet_targets():
            probes_inet[label] = tcp_connect_rtt(host, port)

        snmp = parse_snmp_tcp(read_text("/proc/net/snmp") or "")
        ext = parse_netstat_tcp(read_text("/proc/net/netstat") or "")
        cpu = parse_proc_stat(read_text("/proc/stat") or "")
        load = parse_loadavg(read_text("/proc/loadavg") or "")
        iface = parse_iface_counters(read_text("/proc/net/dev") or "", WAN_IF)
        soft = parse_softnet(read_text("/proc/net/softnet_stat") or "")
        qdisc_text = run_cmd(["tc", "-s", "qdisc", "show", "dev", WAN_IF]) if WAN_IF else None
        qdisc = parse_tc_qdisc(qdisc_text) if qdisc_text else {}
        out_delta, out_now = outbound_byte_deltas(self.prev_out)
        host_up = None
        up_text = read_text("/proc/uptime")
        if up_text:
            try:
                host_up = int(float(up_text.split()[0]))
            except (ValueError, IndexError):
                host_up = None
        prox_up = proxy_uptime()

        with self.lock:
            if client_rtts:
                self.legs.setdefault(("client_to_entry", ""), []).extend(client_rtts)
            for label, rtts in exit_rtts.items():
                if rtts:
                    self.legs.setdefault(("entry_to_exit", label), []).extend(rtts)
                self.syn_sent[("entry_to_exit", label)] = self.syn_sent.get(("entry_to_exit", label), 0) + syn.get(label, 0)
            for label, rtt in probes_exit.items():
                key = ("entry_to_exit", label)
                if rtt is None:
                    self.probe_fail[key] = self.probe_fail.get(key, 0) + 1
                else:
                    self.probe_ok.setdefault(key, []).append(rtt)
                    self.legs.setdefault(key, []).append(rtt)
            inet_rtts = []
            inet_fail = 0
            for label, rtt in probes_inet.items():
                if rtt is None:
                    inet_fail += 1
                else:
                    inet_rtts.append(rtt)
            if inet_rtts:
                self.legs.setdefault(("exit_to_internet", ""), []).extend(inet_rtts)
            if inet_fail:
                self.probe_fail[("exit_to_internet", "")] = self.probe_fail.get(("exit_to_internet", ""), 0) + inet_fail
            if inet_rtts:
                self.probe_ok.setdefault(("exit_to_internet", ""), []).extend(inet_rtts)

            w = self.window
            w["samples"] += 1
            if self.prev_tcp and snmp:
                d_out = snmp.get("OutSegs", 0) - self.prev_tcp.get("OutSegs", 0)
                d_re = snmp.get("RetransSegs", 0) - self.prev_tcp.get("RetransSegs", 0)
                if d_out < 0:
                    d_out, d_re = snmp.get("OutSegs", 0), snmp.get("RetransSegs", 0)
                if d_out > 0:
                    w["retransPct"] = max(0.0, 100.0 * max(0, d_re) / d_out)
            if self.prev_ext and ext:
                dt = ext.get("TCPTimeouts", 0) - self.prev_ext.get("TCPTimeouts", 0)
                dl = ext.get("TCPLostRetransmit", 0) - self.prev_ext.get("TCPLostRetransmit", 0)
                w["tcpTimeouts"] += dt if dt >= 0 else ext.get("TCPTimeouts", 0)
                w["tcpLostRetransmit"] += dl if dl >= 0 else ext.get("TCPLostRetransmit", 0)
            steal = cpu_share(self.prev_cpu, cpu, "steal")
            softirq = cpu_share(self.prev_cpu, cpu, "softirq")
            iowait = cpu_share(self.prev_cpu, cpu, "iowait")
            if steal is not None:
                w["cpuStealPct"] = steal
            if softirq is not None:
                w["cpuSoftirqPct"] = softirq
            if iowait is not None:
                w["cpuIowaitPct"] = iowait
            if load is not None:
                w["loadPerCore"] = load / float(nproc())
            if self.prev_iface and iface:
                def delta(a, b):
                    return a - b if a >= b else a
                secs = float(LATENCY_INTERVAL)
                w["bpsRx"] = int(delta(iface.get("rxBytes", 0), self.prev_iface.get("rxBytes", 0)) * 8 / secs)
                w["bpsTx"] = int(delta(iface.get("txBytes", 0), self.prev_iface.get("txBytes", 0)) * 8 / secs)
                w["ifaceDrops"] += delta(iface.get("rxDrop", 0) + iface.get("txDrop", 0),
                                         self.prev_iface.get("rxDrop", 0) + self.prev_iface.get("txDrop", 0))
                w["ifaceErrors"] += delta(iface.get("rxErrs", 0) + iface.get("txErrs", 0),
                                          self.prev_iface.get("rxErrs", 0) + self.prev_iface.get("txErrs", 0))
            if self.prev_soft and soft:
                dd = soft.get("dropped", 0) - self.prev_soft.get("dropped", 0)
                ds = soft.get("squeezed", 0) - self.prev_soft.get("squeezed", 0)
                w["softnetDropped"] += dd if dd >= 0 else soft.get("dropped", 0)
                w["softnetSqueezed"] += ds if ds >= 0 else soft.get("squeezed", 0)
            if qdisc:
                if self.prev_qdisc:
                    dd = qdisc.get("drops", 0) - self.prev_qdisc.get("drops", 0)
                    w["qdiscDrops"] += dd if dd >= 0 else qdisc.get("drops", 0)
                w["qdiscBacklog"] = qdisc.get("backlog", 0)
                w["qdiscOverlimits"] = qdisc.get("overlimits", 0)
            if out_delta:
                w.setdefault("balancerExits", {})
                for tag, val in out_delta.items():
                    w["balancerExits"][tag] = w["balancerExits"].get(tag, 0) + val
            self.prev_tcp = snmp or self.prev_tcp
            self.prev_ext = ext or self.prev_ext
            self.prev_cpu = cpu or self.prev_cpu
            self.prev_iface = iface or self.prev_iface
            self.prev_soft = soft or self.prev_soft
            self.prev_qdisc = qdisc or self.prev_qdisc
            self.prev_out = out_now or self.prev_out
            self.last_host_uptime = host_up
            self.last_proxy_uptime = prox_up

    def snapshot(self, peers=None):
        """The minute's aggregate, then a fresh window. None when nothing was sampled."""
        with self.lock:
            if self.window["samples"] <= 0 and not self.legs:
                return None
            legs = []
            keys = set(self.legs) | set(self.probe_fail) | set(self.syn_sent) | set(self.probe_ok)
            for leg, target in sorted(keys):
                summary = rtt_summary(self.legs.get((leg, target), []))
                probes = self.probe_ok.get((leg, target), [])
                row = {"leg": leg, "target": target, **summary,
                       "probeRttMs": round(percentile(probes, 50), 2) if probes else None,
                       "probeFailCount": int(self.probe_fail.get((leg, target), 0)),
                       "synSent": int(self.syn_sent.get((leg, target), 0))}
                legs.append(row)
            host = dict(self.window)
            host.pop("samples", None)
            block = {
                "legs": legs,
                "host": host,
                "uptime": self.last_host_uptime,
                "proxyUptime": self.last_proxy_uptime,
            }
            top = top_peer_share(peers)
            if top:
                block["topPeer"] = top
            self.legs, self.syn_sent, self.probe_fail, self.probe_ok = {}, {}, {}, {}
            self.window = self._empty_window()
            return block


LATENCY = LatencySampler()


def latency_loop():
    while True:
        try:
            LATENCY.sample()
        except Exception as e:
            log("latency: %s" % e)
        time.sleep(LATENCY_INTERVAL)


# ---------- sticky exit routing (version 6) ----------

STICKY_RULE_PREFIX = "sticky-"
STICKY_PIN_PREFIX = "pin-"
EXIT_TAG_PREFIX = "boop-exit-"


def load_xray_config(path=None):
    """The local Xray config as a dict, or None when it cannot be read."""
    try:
        with open(path or XRAY_CONFIG) as f:
            doc = json.load(f)
        return doc if isinstance(doc, dict) else None
    except (OSError, ValueError):
        return None


def xray_identity():
    """PID of the configured Xray process. Never an arbitrary xray binary on the host."""
    try:
        out = subprocess.run(
            ["systemctl", "show", "-p", "MainPID", "--value", XRAY_SERVICE],
            capture_output=True, text=True, timeout=3,
        )
        pid = int((out.stdout or "").strip() or "0")
        if out.returncode == 0 and pid > 0:
            return pid
    except (OSError, ValueError, subprocess.TimeoutExpired):
        pass
    api_port = (XRAY_API.rsplit(":", 1)[-1] if XRAY_API else "")
    config_path = os.path.realpath(XRAY_CONFIG)
    listen_pid = None
    config_pid = None
    try:
        for name in os.listdir("/proc"):
            if not name.isdigit():
                continue
            try:
                with open("/proc/%s/cmdline" % name, "rb") as f:
                    cmd = f.read().replace(b"\x00", b" ").decode("utf-8", "replace")
            except OSError:
                continue
            if config_path and config_path in cmd:
                config_pid = int(name)
            if api_port and _pid_listens(int(name), api_port):
                listen_pid = int(name)
    except OSError:
        return listen_pid or config_pid
    return listen_pid or config_pid


def _pid_listens(pid, port):
    try:
        port_hex = "%04X" % int(port)
    except ValueError:
        return False
    for table in ("/proc/%s/net/tcp" % pid, "/proc/net/tcp"):
        try:
            with open(table) as f:
                next(f, None)
                for line in f:
                    parts = line.split()
                    if len(parts) < 2:
                        continue
                    local = parts[1]
                    if local.endswith(":" + port_hex) and parts[3] == "0A":
                        if table.startswith("/proc/%s/" % pid):
                            return True
                        inode = parts[9] if len(parts) > 9 else ""
                        if inode and _pid_has_inode(pid, inode):
                            return True
        except (OSError, StopIteration):
            continue
    return False


def _pid_has_inode(pid, inode):
    fd_dir = "/proc/%s/fd" % pid
    try:
        for fd in os.listdir(fd_dir):
            try:
                if os.readlink(os.path.join(fd_dir, fd)) == "socket:[%s]" % inode:
                    return True
            except OSError:
                continue
    except OSError:
        return False
    return False


def outbound_tag_set(config):
    tags = set()
    for ob in (config or {}).get("outbounds") or []:
        if isinstance(ob, dict) and ob.get("tag"):
            tags.add(ob["tag"])
    return tags


def _is_catch_all(rule, target, managed):
    if not isinstance(rule, dict) or rule.get("user"):
        return False
    if rule.get("balancerTag") != target:
        return False
    tags = rule.get("inboundTag") or []
    if not tags:
        return True
    return any(t in managed for t in tags)


def build_sticky_routing(exit_routing, config, inbound_tags, target_balancer=None):
    """Full routing table: keep every existing rule, insert sticky rules before the catch-all."""
    routing = (config or {}).get("routing") or {}
    managed = list(inbound_tags)
    managed_set = set(managed)
    target = target_balancer or XRAY_STICKY_TARGET_BALANCER or (exit_routing or {}).get("defaultBalancerTag") or "boop-exits"
    kept = []
    for rule in routing.get("rules") or []:
        if not isinstance(rule, dict):
            continue
        tag = str(rule.get("ruleTag") or "")
        if tag.startswith(STICKY_RULE_PREFIX):
            continue
        kept.append(rule)
    sticky = []
    balancers = [b for b in (routing.get("balancers") or []) if isinstance(b, dict) and not str(b.get("tag") or "").startswith(STICKY_PIN_PREFIX)]
    pool = [item.get("outboundTag") for item in ((exit_routing or {}).get("exits") or []) if item.get("outboundTag")]
    for item in (exit_routing or {}).get("exits") or []:
        tag = item.get("outboundTag") or ""
        if not tag:
            continue
        pin = STICKY_PIN_PREFIX + tag
        backups = [t for t in (item.get("backupTags") or []) if t and t != tag]
        fallback = backups[0] if backups else next((t for t in pool if t != tag), tag)
        balancers.append({
            "tag": pin,
            "selector": [tag],
            "strategy": {"type": "random"},
            "fallbackTag": fallback,
        })
        users = [u for u in (item.get("users") or []) if isinstance(u, str) and UUID.match(u.lower())]
        if users:
            sticky.append({
                "type": "field",
                "ruleTag": STICKY_RULE_PREFIX + tag,
                "inboundTag": managed,
                "user": users,
                "balancerTag": pin,
            })
    insert_at = next((i for i, rule in enumerate(kept) if _is_catch_all(rule, target, managed_set)), None)
    if insert_at is None:
        kept.extend(sticky)
        kept.append({
            "type": "field",
            "ruleTag": STICKY_RULE_PREFIX + "fallback",
            "inboundTag": managed,
            "balancerTag": target,
        })
    else:
        kept[insert_at:insert_at] = sticky
    return {"routing": {"balancers": balancers, "rules": kept}}


def validate_sticky_routing(payload, config=None):
    """True when pin selectors, fallbacks and preserved rules point at real outbounds."""
    if not isinstance(payload, dict):
        return False
    routing = payload.get("routing")
    if not isinstance(routing, dict):
        return False
    rules, balancers = routing.get("rules"), routing.get("balancers")
    if not isinstance(rules, list) or not rules or not isinstance(balancers, list):
        return False
    outbound_tags = outbound_tag_set(config) if config is not None else set()
    balancer_tags = {b.get("tag") for b in balancers if isinstance(b, dict)}
    for b in balancers:
        if not isinstance(b, dict):
            return False
        tag = str(b.get("tag") or "")
        if not tag.startswith(STICKY_PIN_PREFIX):
            continue
        selector = b.get("selector") or []
        fallback = b.get("fallbackTag")
        if outbound_tags:
            if any(s not in outbound_tags for s in selector):
                return False
            if fallback and fallback not in outbound_tags:
                return False
    for rule in rules:
        if not isinstance(rule, dict) or rule.get("type") != "field":
            return False
        balancer, outbound = rule.get("balancerTag"), rule.get("outboundTag")
        if not balancer and not outbound:
            return False
        if balancer and balancer not in balancer_tags:
            return False
        if outbound and outbound_tags and outbound not in outbound_tags:
            return False
        users = rule.get("user")
        if users is not None and (not isinstance(users, list) or any(not isinstance(u, str) for u in users)):
            return False
    return True


class StickyRouting:
    """Applies exitRouting from the peer list without restarting Xray."""

    def __init__(self):
        self.applied = None
        self.pid = None

    def apply(self, res, inbound_tags):
        if not XRAY_STICKY_ROUTING:
            return self.applied
        routing = None
        if isinstance(res, dict):
            routing = res.get("exitRouting") or res.get("routing")
        if not isinstance(routing, dict) or routing.get("mode", "sticky") != "sticky":
            return self.applied
        inbound_tags = XRAY_STICKY_INBOUNDS or inbound_tags
        revision = str(routing.get("revision") or "")
        if not revision:
            return self.applied
        pid = xray_identity()
        restarted = self.pid is not None and pid is not None and pid != self.pid
        self.pid = pid if pid is not None else self.pid
        if revision == self.applied and not restarted:
            return self.applied
        config = load_xray_config()
        if config is None:
            log("sticky routing: cannot read %s; leaving existing Xray routing intact" % XRAY_CONFIG)
            return self.applied
        payload = build_sticky_routing(routing, config, inbound_tags, XRAY_STICKY_TARGET_BALANCER or None)
        if not validate_sticky_routing(payload, config):
            log("sticky routing: payload failed validation; leaving existing Xray routing intact")
            return self.applied
        fd, path = tempfile.mkstemp(prefix="boop-adrules-", suffix=".json")
        try:
            with os.fdopen(fd, "w") as f:
                json.dump(payload, f)
            xray("adrules", path)
            self.applied = revision
            log("sticky routing: applied revision %s" % revision)
        except (XrayError, OSError, ValueError) as e:
            log("sticky routing: %s; leaving existing Xray routing intact" % e)
        finally:
            try:
                os.unlink(path)
            except OSError:
                pass
        return self.applied


STICKY = StickyRouting()


# ---------- both ----------

def sync_once(version):
    """One long poll; applies the list when it changed and, for VLESS, after every poll anyway."""
    path = "/v1/node/peers" + ("?version=" + version if version else "")
    res = api("GET", path, timeout=40)
    if VLESS:
        if res.get("balancer") and not ENV.get("XRAY_BALANCER"):
            BALANCER.tag = res["balancer"]
        apply_vless(res["peers"], res.get("inbounds"))
        if XRAY_IP_LIMIT:
            IP_BLOCKS.apply(res.get("ipLimitMode") or "off", res.get("ipBlocks") or [])
        tags = XRAY_STICKY_INBOUNDS or [tag for tag, _ in inbound_specs({i.get("tag"): i.get("flow", "") for i in (res.get("inbounds") or [])})]
        STICKY.apply(res, tags or [t for t, _ in inbound_specs()])
    elif res["version"] != version:
        apply(res["peers"])
        write_limits(res.get("limit"))
    return res["version"]


def sync_loop():
    version = None
    while True:
        try:
            version = sync_once(version)
        except urllib.error.HTTPError as e:
            log("main server answered %s; retrying" % e.code)
            version = None
            time.sleep(10 if e.code != 401 else 60)
        except Exception as e:  # network down, interface or Xray restarting...
            log("sync: %s; retrying" % e)
            version = None
            time.sleep(5)


def cpu_times():
    with open("/proc/stat") as f:
        v = [int(x) for x in f.readline().split()[1:]]
    idle = v[3] + (v[4] if len(v) > 4 else 0)
    steal = v[7] if len(v) > 7 else 0
    return sum(v), idle, steal


def tcp_retrans():
    """Cumulative TCP RetransSegs from /proc/net/snmp, or None when the file is missing."""
    try:
        headers = values = None
        with open("/proc/net/snmp") as f:
            for line in f:
                if line.startswith("Tcp:"):
                    parts = line.split()
                    if headers is None:
                        headers = parts
                    else:
                        values = parts
                        break
        if not headers or not values or "RetransSegs" not in headers:
            return None
        return int(values[headers.index("RetransSegs")])
    except (OSError, ValueError, IndexError):
        return None


def panel_ping():
    """TCP connect time to the panel host, and loss over three tries. ICMP is not required."""
    host = urllib.parse.urlparse(URL).hostname
    if not host:
        return None, None
    port = urllib.parse.urlparse(URL).port or (443 if URL.startswith("https://") else 80)
    times = []
    lost = 0
    for _ in range(3):
        t0 = time.time()
        try:
            sock = socket.create_connection((host, port), timeout=1.5)
            sock.close()
            times.append((time.time() - t0) * 1000.0)
        except OSError:
            lost += 1
    ping = (sum(times) / len(times)) if times else None
    return ping, (lost * 100.0 / 3.0)


def system(prev):
    total, idle, steal_ticks = cpu_times()
    cpu = 0.0
    steal = None
    retrans = tcp_retrans()
    retrans_delta = None
    if prev:
        dt, di = total - prev[0], idle - prev[1]
        cpu = max(0.0, min(1.0, 1 - di / dt)) if dt > 0 else 0.0
        if dt > 0:
            steal = max(0.0, min(1.0, (steal_ticks - prev[2]) / dt))
        if retrans is not None and prev[3] is not None and retrans >= prev[3]:
            retrans_delta = retrans - prev[3]
    mem = {}
    with open("/proc/meminfo") as f:
        for line in f:
            k, v = line.split(":", 1)
            mem[k] = int(v.split()[0]) * 1024
    rx = tx = 0
    with open("/proc/net/dev") as f:
        for line in f.readlines()[2:]:
            name, rest = line.split(":", 1)
            if name.strip() == WAN_IF:
                d = rest.split()
                rx, tx = int(d[0]), int(d[8])
    with open("/proc/uptime") as f:
        uptime = int(float(f.read().split()[0]))
    # Issue #115: free and total space of the root disk for the status page (older agents leave it out).
    try:
        st = os.statvfs("/")
        disk_free, disk_total = st.f_bavail * st.f_frsize, st.f_blocks * st.f_frsize
    except OSError:
        disk_free = disk_total = 0
    ping, loss = panel_ping()
    info = {"cpu": cpu, "memUsed": mem.get("MemTotal", 0) - mem.get("MemAvailable", 0), "memTotal": mem.get("MemTotal", 0),
            "rxBytes": rx, "txBytes": tx, "uptime": uptime,
            "diskFree": disk_free, "diskTotal": disk_total}
    if steal is not None:
        info["steal"] = steal
    if loss is not None:
        info["packetLoss"] = loss
    if retrans_delta is not None:
        info["tcpRetrans"] = retrans_delta
    if ping is not None:
        info["pingMs"] = ping
    return info, (total, idle, steal_ticks, retrans)


def classes():
    """BitTorrent counters per device from the traffic classes service (traffic.py), if it runs."""
    try:
        with open(CLASSES_FILE) as f:
            doc = json.load(f)
        if time.time() - doc.get("updatedAt", 0) > 300:
            return {}, "stale"
        return doc.get("peers", {}), "ok" if doc.get("ok") else (doc.get("error") or "error")
    except (OSError, ValueError):
        return {}, "off"


def report_once(prev):
    info, prev = system(prev)
    if VLESS:
        info["classes"] = "off"
        peers = vless_peers()
    else:
        torrent, info["classes"] = classes()
        peers = []
        for k, v in dump().items():
            p = {"publicKey": k, "rx": v[1], "tx": v[2], "lastHandshake": v[3],
                 "torrentRx": torrent.get(k, {}).get("torrentRx", 0), "torrentTx": torrent.get(k, {}).get("torrentTx", 0)}
            if v[4]:
                p["endpoint"] = v[4]
            peers.append(p)
    info["agent"] = AGENT_VERSION
    body = {"protocol": PROTOCOL, "peers": peers, "system": info}
    balancer = BALANCER.fetch() if VLESS else None
    if balancer:
        body["balancer"] = balancer
    latency = LATENCY.snapshot(peers)
    if latency:
        body["latency"] = latency
    if VLESS and STICKY.applied:
        body["routingRevision"] = STICKY.applied
    api("POST", "/v1/node/report", body, timeout=30)
    return prev


def report_loop():
    prev = None
    while True:
        try:
            prev = report_once(prev)
        except Exception as e:
            log("report: %s" % e)
        time.sleep(60)


if __name__ == "__main__":
    where = "Xray API %s, inbounds %s" % (XRAY_API, XRAY_INBOUNDS) if VLESS else IFACE
    log("Boop node agent: %s on %s, main server %s" % (PROTOCOL, where, URL))
    threading.Thread(target=latency_loop, daemon=True).start()
    threading.Thread(target=report_loop, daemon=True).start()
    try:
        sync_loop()
    except KeyboardInterrupt:
        sys.exit(0)

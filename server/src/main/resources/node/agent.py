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
"""
import json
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

AGENT_VERSION = "4"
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
        return {"tag": self.tag, "selected": selected, "override": override}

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
        return {"tag": self.tag, "selected": selected, "override": override}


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


# ---------- both ----------

def sync_once(version):
    """One long poll; applies the list when it changed and, for VLESS, after every poll anyway."""
    path = "/v1/node/peers" + ("?version=" + version if version else "")
    res = api("GET", path, timeout=40)
    if VLESS:
        if res.get("balancer") and not ENV.get("XRAY_BALANCER"):
            BALANCER.tag = res["balancer"]
        apply_vless(res["peers"], res.get("inbounds"))
        IP_BLOCKS.apply(res.get("ipLimitMode") or "off", res.get("ipBlocks") or [])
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
    threading.Thread(target=report_loop, daemon=True).start()
    try:
        sync_loop()
    except KeyboardInterrupt:
        sys.exit(0)

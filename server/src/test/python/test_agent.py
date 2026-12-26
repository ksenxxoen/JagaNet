"""Tests for the node agent (server/src/main/resources/node/agent.py), Xray's API mocked.

Run: python3 -m unittest discover -s server/src/test/python   (AgentScriptTest runs it in :server:test)
The fake Xray answers like Xray-core 26.x does (outputs recorded from `xray api` on a real one).
"""
import importlib.util
import json
import os
import pathlib
import subprocess
import tempfile
import time
import unittest
from unittest import mock

AGENT = pathlib.Path(__file__).resolve().parents[2] / "main" / "resources" / "node" / "agent.py"
U1 = "6286d380-3d9c-4118-b62e-8b761a279e20"
U2 = "11111111-2222-4333-8444-555555555555"
U3 = "99999999-aaaa-4bbb-8ccc-dddddddddddd"


def load_agent(env):
    d = tempfile.mkdtemp()
    path = os.path.join(d, "env")
    with open(path, "w") as f:
        f.write("".join("%s=%s\n" % kv for kv in env.items()))
    with mock.patch.dict(os.environ, {"JAGANET_NODE_ENV": path}):
        spec = importlib.util.spec_from_file_location("agent_under_test_%d" % id(env), AGENT)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
    return mod


class FakeXray:
    """Inbounds with their users and per-user counters, behind `xray api ...` as subprocess.run sees it."""

    def __init__(self, tags=("vision", "xhttp")):
        self.inbounds = {t: {} for t in tags}  # tag -> email -> account
        self.stats = {}  # counter name -> value
        self.calls = []
        self.up = True
        self.online = {}  # email -> {ip: last seen}, as with "statsUserOnline": true
        self.has_all = True  # statsonlineiplist -all (newer builds)
        self.balancers = {}  # tag -> {"selected": [...], "override": ""}; empty = no RoutingService
        self.bi_json = True  # bi -json (newer builds)

    def restart(self):
        """Xray restarted: users added through the API are gone, counters start from zero."""
        for t in self.inbounds:
            self.inbounds[t] = {}
        self.stats = {}

    def run(self, cmd, capture_output=True, text=True, timeout=None, **kw):
        assert cmd[0] == "/usr/local/bin/xray" and cmd[1] == "api" and cmd[3] == "--server=127.0.0.1:10085", cmd
        sub, args = cmd[2], cmd[4:]
        self.calls.append((sub, args))
        if not self.up:
            return subprocess.CompletedProcess(cmd, 1, "", "failed to dial 127.0.0.1:10085\n")
        out = getattr(self, "do_" + sub)(args)
        if isinstance(out, tuple):
            return subprocess.CompletedProcess(cmd, out[0], "", out[1])
        return subprocess.CompletedProcess(cmd, 0, out, "")

    def do_inbounduser(self, args):
        tag = args[0].split("=", 1)[1]
        if tag not in self.inbounds:
            return 1, "failed to get inbound user: rpc error: code = Unknown desc = app/proxyman/command: failed to get handler: %s > app/proxyman/inbound: handler not found: %s\n" % (tag, tag)
        users = self.inbounds[tag]
        if not users:
            return "{}\n\n"
        return json.dumps({"users": [{"account": dict(a, _TypedMessage_="xray.proxy.vless.Account"), "email": e}
                                     for e, a in users.items()]}, indent=4) + "\n\n"

    def do_adu(self, args):
        with open(args[0]) as f:
            doc = json.load(f)
        lines, n = [], 0
        for inb in doc["inbounds"]:
            assert inb["port"] and inb["protocol"] == "vless" and inb["settings"]["decryption"] == "none"
            lines.append("processing inbound: " + inb["tag"])
            for c in inb["settings"]["clients"]:
                lines.append("add user: " + c["email"])
                users = self.inbounds[inb["tag"]]
                if c["email"] in users:
                    lines.append("rpc error: code = Unknown desc = proxy/vless: User %s already exists." % c["email"])
                else:
                    users[c["email"]] = {"id": c["id"], **({"flow": c["flow"]} if c.get("flow") else {})}
                    lines.append("result: ok")
                    n += 1
        return "\n".join(lines + ["Added %d user(s) in total." % n]) + "\n"

    def do_rmu(self, args):
        tag, emails = args[0].split("=", 1)[1], args[1:]
        lines, n = [], 0
        for e in emails:
            lines.append("remove user: " + e)
            if self.inbounds[tag].pop(e, None) is None:
                lines.append("rpc error: code = Unknown desc = proxy/vless: User %s not found." % e)
            else:
                n += 1
        return "\n".join(lines + ["Removed %d user(s) in total." % n]) + "\n"

    def do_statsonlineiplist(self, args):
        if args == ["-all"]:
            if not self.has_all:
                return 2, "flag provided but not defined: -all\nusage: xray api statsonlineiplist [--server=127.0.0.1:8080] [-email '']\n"
            users = [{"email": e, "ips": [{"ip": ip, "lastSeen": ts} for ip, ts in ips.items()]} for e, ips in self.online.items() if ips]
            return (json.dumps({"users": users}, indent=4) if users else "{}") + "\n"
        assert args[0] == "-email", args
        ips = self.online.get(args[1])
        if ips is None:
            return 1, "failed to get stats: rpc error: code = NotFound desc = user>>>%s>>>online not found.\n" % args[1]
        return json.dumps({"name": "user>>>%s>>>online" % args[1], "ips": ips}, indent=4) + "\n"

    def do_statsgetallonlineusers(self, args):
        names = ["user>>>%s>>>online" % e for e, ips in self.online.items() if ips]
        return (json.dumps({"users": names}, indent=4) if names else "{}") + "\n"

    def do_bi(self, args):
        """Like main/commands/all/api/balancer_info.go: protojson with -json, else showBalancerInfo's table."""
        json_out = args[0] == "-json"
        if json_out and not self.bi_json:
            return 2, "flag provided but not defined: -json\n"
        tag = args[-1]
        if not self.balancers:
            return 1, "failed to get health information: rpc error: code = Unimplemented desc = unknown service xray.app.router.command.RoutingService\n"
        b = self.balancers[tag]
        if json_out:
            msg = {"principleTarget": {"tag": b["selected"]}}
            if b["override"]:
                msg["override"] = {"target": b["override"]}
            return json.dumps({"balancer": msg}, indent=2) + "\n"
        rows = []
        if b["override"]:
            rows += ["  - Selecting Override:", "    %-4d%-14s " % (1, b["override"])]
        rows.append("  - Selects:")
        rows += ["    %-4d%-14s " % (i + 1, t) for i, t in enumerate(b["selected"])]
        return "\n".join(rows) + "\n"

    def do_statsquery(self, args):
        assert args == ["-pattern", "user>>>"], args
        stat = [{"name": k, **({"value": v} if v else {})} for k, v in self.stats.items()]
        if not stat:
            return "{}\n\n"
        return json.dumps({"stat": stat}, indent=4) + "\n\n"

    def do_adrules(self, args):
        path = args[-1]
        with open(path) as f:
            self.last_rules = json.load(f)
        if getattr(self, "adrules_fail", False):
            return 1, "failed to add routing rule\n"
        return "{}\n"


VLESS_ENV = {"JAGANET_URL": "https://panel.example.com/", "NODE_TOKEN": "t" * 30, "PROTOCOL": "vless",
             "XRAY_BIN": "/usr/local/bin/xray", "XRAY_API": "127.0.0.1:10085", "XRAY_INBOUNDS": "vision,xhttp", "WAN_IF": "eth0"}


class VlessAgentTest(unittest.TestCase):
    def setUp(self):
        self.agent = load_agent(VLESS_ENV)
        self.xray = FakeXray()
        p = mock.patch.object(self.agent.subprocess, "run", self.xray.run)
        p.start()
        self.addCleanup(p.stop)

    def peers(self, *uuids):
        return [{"publicKey": u, "address": "10.9.0.%d" % (i + 2)} for i, u in enumerate(uuids)]

    def test_adds_users_to_every_inbound_with_the_panels_flows(self):
        inbounds = [{"tag": "vision", "flow": "xtls-rprx-vision"}, {"tag": "xhttp", "flow": ""}]
        self.assertEqual((4, 0), self.agent.apply_vless(self.peers(U1, U2), inbounds))
        self.assertEqual({U1: {"id": U1, "flow": "xtls-rprx-vision"}, U2: {"id": U2, "flow": "xtls-rprx-vision"}}, self.xray.inbounds["vision"])
        self.assertEqual({U1: {"id": U1}, U2: {"id": U2}}, self.xray.inbounds["xhttp"])

    def test_env_flow_wins_over_the_panel(self):
        self.agent.XRAY_INBOUNDS = "vision:xtls-rprx-vision,xhttp"
        self.agent.apply_vless(self.peers(U1), [])
        self.assertEqual("xtls-rprx-vision", self.xray.inbounds["vision"][U1]["flow"])
        self.assertNotIn("flow", self.xray.inbounds["xhttp"][U1])

    def test_removes_only_managed_users_and_is_idempotent(self):
        self.xray.inbounds["vision"]["owner-test@example.com"] = {"id": U3}
        self.agent.apply_vless(self.peers(U1, U2))
        self.assertEqual((0, 2), self.agent.apply_vless(self.peers(U2)))
        self.assertEqual({U2, "owner-test@example.com"}, set(self.xray.inbounds["vision"]))
        self.assertEqual({U2}, set(self.xray.inbounds["xhttp"]))
        calls = len(self.xray.calls)
        self.assertEqual((0, 0), self.agent.apply_vless(self.peers(U2)))
        self.assertEqual(["inbounduser", "inbounduser"], [c[0] for c in self.xray.calls[calls:]])

    def test_rejects_anything_but_uuids(self):
        self.agent.apply_vless(self.peers("-tag=evil", "not a uuid", U1.upper()))
        self.assertEqual({U1}, set(self.xray.inbounds["vision"]))

    def test_users_come_back_after_an_xray_restart(self):
        answers = [{"version": "v1", "peers": self.peers(U1, U2), "inbounds": [{"tag": "vision", "flow": "xtls-rprx-vision"}]}] * 2
        with mock.patch.object(self.agent, "api", side_effect=lambda *a, **k: answers.pop(0)) as api:
            self.assertEqual("v1", self.agent.sync_once(None))
            self.xray.restart()
            # Same version: the long poll timed out, the users are put back anyway.
            self.assertEqual("v1", self.agent.sync_once("v1"))
        self.assertEqual({U1, U2}, set(self.xray.inbounds["vision"]))
        self.assertEqual({U1, U2}, set(self.xray.inbounds["xhttp"]))
        self.assertEqual("/v1/node/peers?version=v1", api.call_args_list[1][0][1])

    def test_xray_down_is_an_error_for_the_retry_loop(self):
        self.xray.up = False
        with self.assertRaises(self.agent.XrayError):
            self.agent.apply_vless(self.peers(U1))

    def test_unknown_inbound_tag_is_an_error(self):
        self.agent.XRAY_INBOUNDS = "vision,nope"
        with self.assertRaises(self.agent.XrayError) as e:
            self.agent.apply_vless(self.peers(U1))
        self.assertIn("handler not found: nope", str(e.exception))

    def test_reports_traffic_from_statsquery(self):
        up, down = "user>>>%s>>>traffic>>>uplink" % U1, "user>>>%s>>>traffic>>>downlink" % U1
        self.xray.stats = {up: 164, down: 0, "inbound>>>vision>>>traffic>>>uplink": 5, "user>>>someone@x>>>traffic>>>uplink": 9}
        self.assertEqual([{"publicKey": U1, "rx": 164, "tx": 0, "lastHandshake": 0, "torrentRx": 0, "torrentTx": 0}], self.agent.vless_peers(now=1000))
        self.xray.stats[down] = 5000
        self.assertEqual(2000, self.agent.vless_peers(now=2000)[0]["lastHandshake"])
        self.assertEqual(2000, self.agent.vless_peers(now=3000)[0]["lastHandshake"])  # no traffic: unchanged
        self.xray.stats = {}
        self.assertEqual([], self.agent.vless_peers(now=4000))

    def test_single_stat_object_and_report_body(self):
        with mock.patch.object(self.agent.subprocess, "run",
                               lambda cmd, **k: subprocess.CompletedProcess(cmd, 0, json.dumps({"stat": {"name": "user>>>%s>>>traffic>>>uplink" % U2, "value": 7}}), "")):
            self.assertEqual({U2: [7, 0]}, self.agent.xray_traffic())
        with mock.patch.object(self.agent, "system", return_value=({"cpu": 0.1}, (1, 1))), \
                mock.patch.object(self.agent, "api") as api:
            self.agent.report_once(None)
        method, path, body = api.call_args[0]
        self.assertEqual(("POST", "/v1/node/report"), (method, path))
        self.assertEqual("vless", body["protocol"])
        self.assertEqual("off", body["system"]["classes"])

    def test_reports_online_ips_from_statsonlineiplist_all(self):
        self.xray.stats = {"user>>>%s>>>traffic>>>uplink" % U1: 10, "user>>>%s>>>traffic>>>uplink" % U2: 20}
        self.xray.online = {U1: {"203.0.113.7": 1761900000, "198.51.100.2": 1761900050}, "someone@x": {"192.0.2.1": 1}}
        peers = {p["publicKey"]: p for p in self.agent.vless_peers(now=1000)}
        self.assertEqual({"203.0.113.7": 1761900000, "198.51.100.2": 1761900050}, peers[U1]["ips"])
        self.assertNotIn("ips", peers[U2])
        self.assertIn(("statsonlineiplist", ["-all"]), self.xray.calls)

    def test_online_ips_per_user_on_xray_without_all(self):
        self.xray.has_all = False
        self.xray.stats = {"user>>>%s>>>traffic>>>uplink" % U1: 10}
        self.xray.online = {U1: {"203.0.113.7": 1761900000}}
        self.assertEqual({"203.0.113.7": 1761900000}, self.agent.vless_peers(now=1000)[0]["ips"])
        self.assertIn(("statsonlineiplist", ["-email", U1]), self.xray.calls)
        # It remembers: the next report goes straight to the per-user way.
        n = len([c for c in self.xray.calls if c == ("statsonlineiplist", ["-all"])])
        self.agent.vless_peers(now=2000)
        self.assertEqual(n, len([c for c in self.xray.calls if c == ("statsonlineiplist", ["-all"])]))

    def test_report_goes_without_ips_when_xray_has_no_online_stats(self):
        self.xray.has_all = False
        self.xray.stats = {"user>>>%s>>>traffic>>>uplink" % U1: 10}
        real = self.xray.run

        def run(cmd, **kw):
            if cmd[2] == "statsgetallonlineusers":
                return subprocess.CompletedProcess(cmd, 1, "", "unknown command\n")
            return real(cmd, **kw)

        with mock.patch.object(self.agent.subprocess, "run", run), mock.patch.object(self.agent, "log") as log:
            self.assertEqual([{"publicKey": U1, "rx": 10, "tx": 0, "lastHandshake": 0, "torrentRx": 0, "torrentTx": 0}], self.agent.vless_peers(now=1))
            self.agent.vless_peers(now=2)
        self.assertEqual(1, log.call_count)

    def test_report_says_the_agent_version(self):
        with mock.patch.object(self.agent, "system", return_value=({"cpu": 0.1}, (1, 1))), mock.patch.object(self.agent, "api") as api:
            self.agent.report_once(None)
        self.assertEqual("6", api.call_args[0][2]["system"]["agent"])
        self.assertNotIn("balancer", api.call_args[0][2], "no balancer named: nothing about it in the report")
        self.assertFalse(any(c[0] == "bi" for c in self.xray.calls))

    def test_entry_reports_the_balancers_choice(self):
        self.xray.balancers = {"boop-exits": {"selected": ["boop-exit-node-fi"], "override": ""}}
        res = {"version": "v1", "peers": self.peers(U1), "inbounds": [], "balancer": "boop-exits"}
        with mock.patch.object(self.agent, "api", return_value=res):
            self.agent.sync_once(None)
        with mock.patch.object(self.agent, "system", return_value=({"cpu": 0.1}, (1, 1))), mock.patch.object(self.agent, "api") as api:
            self.agent.report_once(None)
        self.assertEqual(["boop-exit-node-fi"], api.call_args[0][2]["balancer"]["selected"])
        self.assertIsNone(api.call_args[0][2]["balancer"]["override"])
        self.assertIn(("bi", ["-json", "boop-exits"]), self.xray.calls)

    def test_balancer_text_output_on_xray_without_json(self):
        self.xray.balancers = {"boop-exits": {"selected": ["boop-exit-a", "boop-exit-b"], "override": "boop-exit-b"}}
        self.xray.bi_json = False
        self.agent.BALANCER.tag = "boop-exits"
        self.assertEqual({"tag": "boop-exits", "selected": ["boop-exit-a", "boop-exit-b"], "override": "boop-exit-b"}, self.agent.BALANCER.fetch())
        self.assertIn(("bi", ["boop-exits"]), self.xray.calls)

    def test_report_goes_without_the_balancer_when_xray_has_no_routing_service(self):
        self.agent.BALANCER.tag = "boop-exits"
        with mock.patch.object(self.agent, "system", return_value=({"cpu": 0.1}, (1, 1))), \
                mock.patch.object(self.agent, "api") as api, mock.patch.object(self.agent, "log") as log:
            self.agent.report_once(None)
            self.agent.report_once(None)
        self.assertNotIn("balancer", api.call_args[0][2])
        self.assertEqual(1, log.call_count)

    def test_requests_carry_the_agent_user_agent_and_token(self):
        seen = {}

        class Res:
            def __enter__(self): return self
            def __exit__(self, *a): return False
            def read(self): return b'{"ok": true}'

        def urlopen(req, timeout):
            seen["req"] = req
            return Res()

        with mock.patch.object(self.agent.urllib.request, "urlopen", urlopen):
            self.assertEqual({"ok": True}, self.agent.api("GET", "/v1/node/peers"))
        req = seen["req"]
        self.assertEqual("https://panel.example.com/v1/node/peers", req.full_url)
        self.assertEqual("BoopNodeAgent/6", req.get_header("User-agent"))
        self.assertEqual("Bearer " + "t" * 30, req.get_header("Authorization"))

    def test_sticky_payload_keeps_static_rules_and_pin_fallbacks(self):
        config = {
            "outbounds": [{"tag": "api"}, {"tag": "direct"}, {"tag": "boop-exit-a"}, {"tag": "boop-exit-b"}],
            "routing": {
                "balancers": [{"tag": "boop-exits", "selector": ["boop-exit-"], "strategy": {"type": "leastPing"}, "fallbackTag": "boop-exit-a"}],
                "rules": [
                    {"type": "field", "ruleTag": "api", "inboundTag": ["api"], "outboundTag": "api"},
                    {"type": "field", "inboundTag": ["other-in"], "outboundTag": "direct"},
                    {"type": "field", "inboundTag": ["vision"], "balancerTag": "boop-exits"},
                ],
            }
        }
        routing = {
            "revision": "3",
            "mode": "sticky",
            "defaultBalancerTag": "boop-exits",
            "exits": [
                {"outboundTag": "boop-exit-a", "backupTags": ["boop-exit-b"], "users": [U1]},
                {"outboundTag": "boop-exit-b", "backupTags": ["boop-exit-a"], "users": [U2]},
            ],
        }
        payload = self.agent.build_sticky_routing(routing, config, ["vision"], "boop-exits")
        self.assertTrue(self.agent.validate_sticky_routing(payload, config))
        rules = payload["routing"]["rules"]
        self.assertEqual("api", rules[0]["ruleTag"])
        self.assertTrue(any(r.get("inboundTag") == ["other-in"] for r in rules))
        sticky_at = next(i for i, r in enumerate(rules) if r.get("balancerTag") == "pin-boop-exit-a")
        catch_at = next(i for i, r in enumerate(rules) if r.get("balancerTag") == "boop-exits" and not r.get("user"))
        self.assertLess(sticky_at, catch_at)
        pins = [b for b in payload["routing"]["balancers"] if b["tag"].startswith("pin-")]
        self.assertEqual("boop-exit-b", next(b["fallbackTag"] for b in pins if b["tag"] == "pin-boop-exit-a"))

    def test_sticky_rejects_missing_outbound_tag(self):
        config = {"outbounds": [{"tag": "boop-exit-a"}], "routing": {"rules": [], "balancers": []}}
        routing = {"revision": "1", "mode": "sticky", "exits": [{"outboundTag": "boop-exit-missing", "backupTags": ["boop-exit-a"], "users": [U1]}]}
        payload = self.agent.build_sticky_routing(routing, config, ["vision"], "boop-exits")
        self.assertFalse(self.agent.validate_sticky_routing(payload, config))

    def test_sticky_apply_replaces_rules_only_when_revision_changes(self):
        d = tempfile.mkdtemp()
        path = os.path.join(d, "config.json")
        with open(path, "w") as f:
            json.dump({
                "outbounds": [{"tag": "api"}, {"tag": "boop-exit-a"}, {"tag": "boop-exit-b"}],
                "routing": {"rules": [
                    {"type": "field", "ruleTag": "api", "inboundTag": ["api"], "outboundTag": "api"},
                    {"type": "field", "inboundTag": ["vision"], "balancerTag": "boop-exits"},
                ], "balancers": [{"tag": "boop-exits", "selector": ["boop-exit-"]}]},
            }, f)
        self.agent.XRAY_CONFIG = path
        self.agent.XRAY_STICKY_ROUTING = True
        routing = {"revision": "1", "mode": "sticky", "defaultBalancerTag": "boop-exits",
                   "exits": [{"outboundTag": "boop-exit-a", "backupTags": ["boop-exit-b"], "users": [U1]}]}
        with mock.patch.object(self.agent, "xray_identity", return_value=11):
            self.agent.STICKY.apply({"exitRouting": routing}, ["vision"])
            self.assertEqual("1", self.agent.STICKY.applied)
            calls = [c for c in self.xray.calls if c[0] == "adrules"]
            self.assertEqual(1, len(calls))
            self.agent.STICKY.apply({"exitRouting": routing}, ["vision"])
            self.assertEqual(1, len([c for c in self.xray.calls if c[0] == "adrules"]))
        with mock.patch.object(self.agent, "xray_identity", return_value=12):
            self.agent.STICKY.apply({"exitRouting": routing}, ["vision"])
        self.assertEqual(2, len([c for c in self.xray.calls if c[0] == "adrules"]))

    def test_sticky_apply_leaves_routing_intact_on_api_error(self):
        d = tempfile.mkdtemp()
        path = os.path.join(d, "config.json")
        with open(path, "w") as f:
            json.dump({
                "outbounds": [{"tag": "boop-exit-a"}],
                "routing": {"rules": [{"type": "field", "inboundTag": ["vision"], "balancerTag": "boop-exits"}],
                            "balancers": [{"tag": "boop-exits", "selector": ["boop-exit-"]}]},
            }, f)
        self.agent.XRAY_CONFIG = path
        self.agent.XRAY_STICKY_ROUTING = True
        self.xray.adrules_fail = True
        routing = {"revision": "9", "mode": "sticky", "exits": [{"outboundTag": "boop-exit-a", "backupTags": [], "users": [U1]}]}
        with mock.patch.object(self.agent, "xray_identity", return_value=1), mock.patch.object(self.agent, "log"):
            self.agent.STICKY.apply({"exitRouting": routing}, ["vision"])
        self.assertIsNone(self.agent.STICKY.applied)

    def test_report_includes_applied_routing_revision(self):
        self.agent.STICKY.applied = "4"
        with mock.patch.object(self.agent, "system", return_value=({"cpu": 0.1}, (1, 1))), mock.patch.object(self.agent, "api") as api:
            self.agent.report_once(None)
        self.assertEqual("4", api.call_args[0][2]["routingRevision"])

    def test_sticky_stays_off_without_the_opt_in_flag(self):
        self.agent.XRAY_STICKY_ROUTING = False
        routing = {"revision": "1", "mode": "sticky", "exits": [{"outboundTag": "boop-exit-a", "backupTags": [], "users": [U1]}]}
        self.agent.STICKY.apply({"exitRouting": routing}, ["vision"])
        self.assertFalse(any(c[0] == "adrules" for c in self.xray.calls))

    def test_xray_identity_prefers_the_systemd_main_pid(self):
        def run(cmd, capture_output=True, text=True, timeout=None, **kw):
            if cmd[:3] == ["systemctl", "show", "-p"]:
                return subprocess.CompletedProcess(cmd, 0, "4242\n", "")
            return self.xray.run(cmd, capture_output=capture_output, text=text, timeout=timeout)
        with mock.patch.object(self.agent.subprocess, "run", run):
            self.assertEqual(4242, self.agent.xray_identity())

    def test_balancer_exits_are_only_the_target_balancer_pool(self):
        d = tempfile.mkdtemp()
        path = os.path.join(d, "config.json")
        with open(path, "w") as f:
            json.dump({
                "outbounds": [
                    {"tag": "direct"}, {"tag": "boop-block"},
                    {"tag": "boop-exit-a"}, {"tag": "boop-exit-b"},
                    {"tag": "other-exit-z"},
                ],
                "routing": {"balancers": [
                    {"tag": "boop-exits", "selector": ["boop-exit-"]},
                    {"tag": "other-pool", "selector": ["other-exit-"]},
                ]},
            }, f)
        self.agent.XRAY_CONFIG = path
        self.agent.XRAY_STICKY_TARGET_BALANCER = "boop-exits"
        self.agent.BALANCER.tag = "boop-exits"
        self.assertEqual(["boop-exit-a", "boop-exit-b"], self.agent.balancer_outbound_tags())
        self.assertNotIn("direct", self.agent.balancer_outbound_tags())
        self.assertNotIn("other-exit-z", self.agent.balancer_outbound_tags())

    def test_balancer_report_keeps_connections_when_present(self):
        self.xray.balancers = {"boop-exits": {"selected": ["boop-exit-a"], "override": ""}}
        raw = json.dumps({"balancer": {"principleTarget": {"tag": ["boop-exit-a"]}, "connections": {"boop-exit-a": 3}}})
        parsed = self.agent.BALANCER._parse_json(raw)
        self.assertEqual({"boop-exit-a": 3}, parsed["connections"])


class AwgAgentTest(unittest.TestCase):
    """The AmneziaWG mode keeps working as before."""

    def setUp(self):
        self.agent = load_agent({"JAGANET_URL": "https://panel.example.com", "NODE_TOKEN": "t" * 30, "IFACE": "awg0",
                                 "TOOL": "awg", "PROTOCOL": "amneziawg", "WAN_IF": "eth0"})
        self.cmds = []

        def run(cmd, capture_output=False, text=False, check=False, **kw):
            self.cmds.append(cmd)
            out = "priv\tpub\t51820\toff\nKEY1=\t(none)\t1.2.3.4:5\t10.8.0.2/32\t1700000000\t10\t20\toff\n" if cmd[1] == "show" else ""
            return subprocess.CompletedProcess(cmd, 0, out, "")

        p = mock.patch.object(self.agent.subprocess, "run", run)
        p.start()
        self.addCleanup(p.stop)

    def test_sync_applies_peers_and_limit_only_on_a_new_version(self):
        res = {"version": "v2", "peers": [{"publicKey": "KEY2=", "address": "10.8.0.3"}], "limit": None}
        with mock.patch.object(self.agent, "api", return_value=res), mock.patch.object(self.agent, "write_limits") as wl:
            self.assertEqual("v2", self.agent.sync_once("v1"))
            self.assertEqual("v2", self.agent.sync_once("v2"))
        self.assertEqual(1, wl.call_count)
        self.assertIn(["awg", "set", "awg0", "peer", "KEY1=", "remove"], self.cmds)
        self.assertIn(["awg", "set", "awg0", "peer", "KEY2=", "allowed-ips", "10.8.0.3/32"], self.cmds)
        self.assertFalse(any(c[0] == "xray" for c in self.cmds))

    def test_report_uses_the_interface_dump(self):
        with mock.patch.object(self.agent, "system", return_value=({"cpu": 0.1}, (1, 1))), \
                mock.patch.object(self.agent, "classes", return_value=({}, "off")), \
                mock.patch.object(self.agent, "api") as api:
            self.agent.report_once(None)
        body = api.call_args[0][2]
        self.assertEqual("amneziawg", body["protocol"])
        self.assertEqual([{"publicKey": "KEY1=", "rx": 10, "tx": 20, "lastHandshake": 1700000000, "torrentRx": 0, "torrentTx": 0,
                           "endpoint": "1.2.3.4"}], body["peers"])
        self.assertEqual("6", body["system"]["agent"])
        self.assertNotIn("balancer", body)

    def test_endpoint_ip(self):
        self.assertEqual("1.2.3.4", self.agent.endpoint_ip("1.2.3.4:51820"))
        self.assertEqual("2001:db8::1", self.agent.endpoint_ip("[2001:db8::1]:51820"))
        self.assertIsNone(self.agent.endpoint_ip("(none)"))
        self.assertIsNone(self.agent.endpoint_ip(""))


if __name__ == "__main__":
    unittest.main()



class IpBlocksTest(unittest.TestCase):
    """The concurrent-IP cap touches only chain BOOP-IP-LIMIT and jumps to it on Xray ports."""

    def setUp(self):
        self.agent = load_agent({"JAGANET_URL": "https://panel.example.com", "NODE_TOKEN": "t" * 30,
                                 "PROTOCOL": "vless", "XRAY_BIN": "/usr/local/bin/xray"})
        self.cmds = []
        self.chains = {("iptables",): False, ("ip6tables",): False}
        self.jumps = set()
        self.rules = {("iptables",): [], ("ip6tables",): []}

        def run(cmd, capture_output=True, text=True, timeout=None, **kw):
            self.cmds.append(cmd)
            bin, args = cmd[0], cmd[1:]
            key = (bin,)
            if args[:2] == ["-N", "BOOP-IP-LIMIT"]:
                self.chains[key] = True
                return subprocess.CompletedProcess(cmd, 0, "", "")
            if args[:3] == ["-n", "-L", "BOOP-IP-LIMIT"]:
                return subprocess.CompletedProcess(cmd, 0 if self.chains[key] else 1, "", "")
            if args[:2] == ["-F", "BOOP-IP-LIMIT"]:
                self.rules[key] = []
                return subprocess.CompletedProcess(cmd, 0, "", "")
            if args[:2] == ["-X", "BOOP-IP-LIMIT"]:
                self.chains[key] = False
                return subprocess.CompletedProcess(cmd, 0, "", "")
            if args[0] == "-C" and args[1] == "INPUT":
                return subprocess.CompletedProcess(cmd, 0 if tuple(cmd) in self.jumps else 1, "", "")
            if args[0] == "-I" and args[1] == "INPUT":
                self.jumps.add(tuple(cmd[0:1] + ["-C"] + args[1:]))
                return subprocess.CompletedProcess(cmd, 0, "", "")
            if args[0] == "-D" and args[1] == "INPUT":
                self.jumps.discard(tuple(cmd[0:1] + ["-C"] + args[1:]))
                return subprocess.CompletedProcess(cmd, 0, "", "")
            if args[0] == "-A" and args[1] == "BOOP-IP-LIMIT":
                self.rules[key].append(args)
                return subprocess.CompletedProcess(cmd, 0, "", "")
            return subprocess.CompletedProcess(cmd, 0, "", "")

        self.blocks = self.agent.IpBlocks(run=run)

    def test_enforce_drops_only_on_xray_ports_and_ignores_junk(self):
        self.blocks.apply("enforce", ["203.0.113.9", "junk", "-I", "INPUT", "2001:db8::1"], ports=[443, 8443])
        v4 = [r for r in self.rules[("iptables",)] if r[0] == "-A"]
        v6 = [r for r in self.rules[("ip6tables",)] if r[0] == "-A"]
        self.assertEqual([["-A", "BOOP-IP-LIMIT", "-s", "203.0.113.9", "-j", "DROP"]], v4)
        self.assertEqual([["-A", "BOOP-IP-LIMIT", "-s", "2001:db8::1", "-j", "DROP"]], v6)
        self.assertTrue(any("443" in " ".join(c) and c[0] == "iptables" and "-j" in c and "BOOP-IP-LIMIT" in c for c in self.cmds if c[1] == "-I"))
        self.assertTrue(any("8443" in " ".join(c) and c[0] == "iptables" for c in self.cmds if c[1] == "-I"))
        self.assertFalse(any(c[1] == "-F" and c[2] == "INPUT" for c in self.cmds))
        self.assertFalse(any("DOCKER" in c or "nginx" in " ".join(c) for c in self.cmds))

    def test_observe_and_off_flush_the_chain(self):
        self.blocks.apply("enforce", ["198.51.100.7"], ports=[443])
        self.assertTrue(self.chains[("iptables",)])
        self.blocks.apply("observe", ["198.51.100.7"], ports=[443])
        self.assertFalse(self.chains[("iptables",)])
        self.blocks.apply("enforce", ["198.51.100.7"], ports=[443])
        self.blocks.apply("off", [], ports=[443])
        self.assertFalse(self.chains[("iptables",)])

    def test_xray_tcp_ports_reads_only_vless_inbounds(self):
        d = tempfile.mkdtemp()
        path = os.path.join(d, "config.json")
        with open(path, "w") as f:
            json.dump({"inbounds": [
                {"tag": "vless-vision", "protocol": "vless", "port": 443},
                {"tag": "vless-xhttp", "protocol": "vless", "port": 8443},
                {"tag": "api", "protocol": "dokodemo-door", "port": 10085},
            ]}, f)
        self.assertEqual([443, 8443], self.agent.xray_tcp_ports(path))

    def test_sync_applies_blocks_from_the_peer_list(self):
        res = {"version": "v1", "peers": [], "inbounds": [], "ipLimitMode": "enforce", "ipBlocks": ["203.0.113.8"]}
        with mock.patch.object(self.agent, "apply_vless"), mock.patch.object(self.agent, "api", return_value=res), \
                mock.patch.object(self.agent.IP_BLOCKS, "apply") as apply:
            self.agent.sync_once(None)
        apply.assert_not_called()
        self.agent.XRAY_IP_LIMIT = True
        with mock.patch.object(self.agent, "apply_vless"), mock.patch.object(self.agent, "api", return_value=res), \
                mock.patch.object(self.agent.IP_BLOCKS, "apply") as apply_on:
            self.agent.sync_once(None)
        apply_on.assert_called_once_with("enforce", ["203.0.113.8"])

    def test_system_includes_steal_retrans_and_ping_when_available(self):
        with mock.patch.object(self.agent, "panel_ping", return_value=(12.5, 0.0)):
            info, prev = self.agent.system(None)
            self.assertEqual(4, len(prev))
            time.sleep(0.05)
            info2, _ = self.agent.system(prev)
        self.assertIn("steal", info2)
        self.assertEqual(12.5, info2["pingMs"])
        self.assertEqual(0.0, info2["packetLoss"])

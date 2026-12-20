"""Unit tests for the node agent's latency parsers and aggregation (agent.py version 5)."""
import os
import pathlib
import tempfile
import unittest
from unittest import mock

from test_agent import load_agent

AGENT = pathlib.Path(__file__).resolve().parents[2] / "main" / "resources" / "node" / "agent.py"

SS_TIN = """\
State  Recv-Q Send-Q Local Address:Port  Peer Address:Port
ESTAB  0      0      10.0.0.2:443        203.0.113.10:51234
	 cubic wscale:7,7 rto:240 rtt:42.5/8.1 ato:40 mss:1448
ESTAB  0      0      10.0.0.2:443        203.0.113.11:51235
	 cubic rto:280 rtt:310.2/20.0 ato:40 mss:1448
ESTAB  0      0      10.0.0.2:55555      198.51.100.8:443
	 cubic rto:220 rtt:18.0/3.0 ato:40 mss:1448
SYN-SENT 0    1      10.0.0.2:55556      198.51.100.8:443
ESTAB  0      0      [2001:db8::2]:443   [2001:db8::10]:40000
	 cubic rtt:12.0/1.0
"""

SNMP = """\
Ip: Forwarding DefaultTTL
Ip: 1 64
Tcp: RtoAlgorithm RtoMin RtoMax MaxConn ActiveOpens PassiveOpens AttemptFails EstabResets CurrEstab InSegs OutSegs RetransSegs InErrs OutRsts InCsumErrors
Tcp: 1 200 120000 -1 10 20 0 0 3 1000 2000 40 0 1 0
"""

NETSTAT = """\
TcpExt: SyncookiesSent TCPTimeouts TCPLostRetransmit TCPOrigDataSent
TcpExt: 0 7 2 100
"""

PROC_STAT = """\
cpu  100 0 50 800 20 0 10 20 0 0
cpu0 50 0 25 400 10 0 5 10 0 0
intr 1
"""

TC = """\
qdisc fq_codel 0: root refcnt 2 limit 10240p flows 1024 quantum 1514
 Sent 12345 bytes 100 pkt (dropped 4, overlimits 2 requeues 0)
 backlog 1500b 3p requeues 0
qdisc clsact ffff: parent ffff:fff1
"""

SOFTNET = """\
00000010 00000002 00000003 00000000
00000020 00000004 00000001 00000000
"""


class LatencyParserTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.agent = load_agent({
            "JAGANET_URL": "https://panel.example",
            "NODE_TOKEN": "tok",
            "PROTOCOL": "vless",
            "XRAY_BIN": "/usr/local/bin/xray",
            "WAN_IF": "eth0",
            "LATENCY_INBOUND_PORTS": "443",
            "LATENCY_EXIT_TARGETS": "198.51.100.8:443",
        })

    def test_parse_ss_tin_reads_rtt_and_syn_sent(self):
        socks = self.agent.parse_ss_tin(SS_TIN)
        self.assertEqual(5, len(socks))
        self.assertEqual("ESTAB", socks[0]["state"])
        self.assertEqual(("10.0.0.2", 443), socks[0]["local"])
        self.assertEqual(42.5, socks[0]["rttMs"])
        self.assertEqual(310.2, socks[1]["rttMs"])
        self.assertEqual("SYN-SENT", socks[3]["state"])
        self.assertIsNone(socks[3]["rttMs"])
        self.assertEqual(("2001:db8::2", 443), socks[4]["local"])
        self.assertEqual(12.0, socks[4]["rttMs"])

    def test_parse_ss_tin_empty_and_header_only(self):
        self.assertEqual([], self.agent.parse_ss_tin(""))
        self.assertEqual([], self.agent.parse_ss_tin("State Recv-Q Send-Q Local Address:Port Peer Address:Port\n"))

    def test_parse_snmp_tcp(self):
        row = self.agent.parse_snmp_tcp(SNMP)
        self.assertEqual(40, row["RetransSegs"])
        self.assertEqual(2000, row["OutSegs"])
        self.assertEqual({}, self.agent.parse_snmp_tcp("Ip: a\nIp: 1\n"))

    def test_parse_netstat_tcp(self):
        row = self.agent.parse_netstat_tcp(NETSTAT)
        self.assertEqual(7, row["TCPTimeouts"])
        self.assertEqual(2, row["TCPLostRetransmit"])

    def test_parse_proc_stat(self):
        cpu = self.agent.parse_proc_stat(PROC_STAT)
        self.assertEqual(20, cpu["steal"])
        self.assertEqual(10, cpu["softirq"])
        self.assertEqual(20, cpu["iowait"])
        self.assertEqual({}, self.agent.parse_proc_stat("intr 1\n"))

    def test_parse_tc_qdisc(self):
        q = self.agent.parse_tc_qdisc(TC)
        self.assertEqual(4, q["drops"])
        self.assertEqual(2, q["overlimits"])
        self.assertEqual(3, q["backlog"])
        self.assertEqual({}, self.agent.parse_tc_qdisc("Cannot find device\n"))

    def test_parse_softnet_and_loadavg(self):
        s = self.agent.parse_softnet(SOFTNET)
        self.assertEqual(6, s["dropped"])
        self.assertEqual(4, s["squeezed"])
        self.assertEqual(0.42, self.agent.parse_loadavg("0.42 0.30 0.20 1/200 99\n"))
        self.assertIsNone(self.agent.parse_loadavg(""))

    def test_percentile_and_rtt_summary(self):
        self.assertIsNone(self.agent.percentile([], 50))
        self.assertEqual(10.0, self.agent.percentile([10], 99))
        vals = [10, 20, 30, 40, 50]
        self.assertEqual(30.0, self.agent.percentile(vals, 50))
        self.assertAlmostEqual(46.0, self.agent.percentile(vals, 90), places=5)
        summary = self.agent.rtt_summary([10, 20, 400, 50])
        self.assertEqual(4, summary["sampleCount"])
        self.assertEqual(1, summary["highRttCount"])
        self.assertEqual(400, summary["maxMs"])
        empty = self.agent.rtt_summary([])
        self.assertEqual(0, empty["sampleCount"])
        self.assertIsNone(empty["p50Ms"])

    def test_split_host_port(self):
        self.assertEqual(("1.2.3.4", 443), self.agent.split_host_port("1.2.3.4:443"))
        self.assertEqual(("2001:db8::1", 443), self.agent.split_host_port("[2001:db8::1]:443"))
        self.assertEqual(("*", 443), self.agent.split_host_port("*:443"))
        self.assertIsNone(self.agent.split_host_port(""))

    def test_sample_groups_legs_and_counts_probe_failures(self):
        sampler = self.agent.LatencySampler()
        files = {
            "/proc/net/snmp": SNMP,
            "/proc/net/netstat": NETSTAT,
            "/proc/stat": PROC_STAT,
            "/proc/loadavg": "0.80 0.4 0.3 1/1 1\n",
            "/proc/net/dev": "Inter-|   Receive\n face |bytes packets errs drop fifo frame compressed multicast|bytes packets errs drop fifo colls carrier compressed\n  eth0: 1000 1 0 0 0 0 0 0 2000 1 0 0 0 0 0 0\n",
            "/proc/net/softnet_stat": SOFTNET,
            "/proc/uptime": "1000.0 0.0\n",
        }

        def fake_read(path):
            return files.get(path)

        def fake_cmd(args, timeout=4):
            if args[:2] == ["ss", "-tin"]:
                return SS_TIN
            if args[:2] == ["tc", "-s"]:
                return TC
            return None

        probes = {("198.51.100.8", 443): 22.0, ("1.1.1.1", 443): 11.0, ("8.8.8.8", 443): None}

        def fake_probe(host, port, timeout=None):
            return probes.get((host, int(port)))

        with mock.patch.object(self.agent, "read_text", fake_read), \
                mock.patch.object(self.agent, "run_cmd", fake_cmd), \
                mock.patch.object(self.agent, "tcp_connect_rtt", fake_probe), \
                mock.patch.object(self.agent, "proxy_uptime", return_value=900), \
                mock.patch.object(self.agent, "outbound_byte_deltas", return_value=({}, {})):
            sampler.sample()
            # Second sample so deltas exist.
            files["/proc/net/snmp"] = SNMP.replace("2000 40", "3000 50")
            files["/proc/stat"] = "cpu  120 0 60 820 22 0 14 24 0 0\n"
            files["/proc/net/dev"] = "Inter-|   Receive\n face |bytes packets errs drop fifo frame compressed multicast|bytes packets errs drop fifo colls carrier compressed\n  eth0: 2000 1 0 1 0 0 0 0 4000 1 0 0 0 0 0 0\n"
            sampler.sample()
        block = sampler.snapshot([{"publicKey": "peer-a", "rx": 80, "tx": 20}, {"publicKey": "peer-b", "rx": 10, "tx": 0}])
        self.assertIsNotNone(block)
        by_leg = {(r["leg"], r["target"]): r for r in block["legs"]}
        client = by_leg[("client_to_entry", "")]
        self.assertGreaterEqual(client["sampleCount"], 2)
        self.assertGreaterEqual(client["highRttCount"], 1)
        exit_leg = by_leg[("entry_to_exit", "198.51.100.8:443")]
        self.assertEqual(22.0, exit_leg["probeRttMs"])
        self.assertGreaterEqual(exit_leg["synSent"], 1)
        inet = by_leg[("exit_to_internet", "")]
        self.assertGreaterEqual(inet["probeFailCount"], 1)
        self.assertEqual(11.0, inet["probeRttMs"])
        self.assertIsNotNone(block["host"]["retransPct"])
        self.assertEqual("peer-a", block["topPeer"]["id"])
        self.assertGreater(block["topPeer"]["share"], 0.8)
        self.assertEqual(900, block["proxyUptime"])

    def test_missing_tools_degrade_to_empty_parts(self):
        sampler = self.agent.LatencySampler()
        with mock.patch.object(self.agent, "read_text", return_value=None), \
                mock.patch.object(self.agent, "run_cmd", return_value=None), \
                mock.patch.object(self.agent, "tcp_connect_rtt", return_value=None), \
                mock.patch.object(self.agent, "proxy_uptime", return_value=None), \
                mock.patch.object(self.agent, "outbound_byte_deltas", return_value=({}, {})):
            sampler.sample()
        block = sampler.snapshot([])
        self.assertIsNotNone(block)
        inet = next(r for r in block["legs"] if r["leg"] == "exit_to_internet")
        self.assertGreaterEqual(inet["probeFailCount"], 1)
        self.assertIsNone(block["host"]["retransPct"])

    def test_snapshot_is_none_before_any_sample(self):
        self.assertIsNone(self.agent.LatencySampler().snapshot())

    def test_report_includes_latency_when_sampled(self):
        agent = self.agent
        agent.LATENCY.window["samples"] = 1
        agent.LATENCY.legs[("client_to_entry", "")] = [12.0, 18.0]
        with mock.patch.object(agent, "system", return_value=({"cpu": 0.1}, (1, 1))), \
                mock.patch.object(agent, "vless_peers", return_value=[]), \
                mock.patch.object(agent, "api") as api:
            agent.report_once(None)
        body = api.call_args[0][2]
        self.assertEqual("5", body["system"]["agent"])
        self.assertIn("latency", body)
        self.assertEqual("client_to_entry", body["latency"]["legs"][0]["leg"])

    def test_v4_shaped_report_without_samples_omits_latency(self):
        agent = load_agent({
            "JAGANET_URL": "https://panel.example",
            "NODE_TOKEN": "tok",
            "PROTOCOL": "amneziawg",
            "IFACE": "awg0",
            "TOOL": "awg",
        })
        with mock.patch.object(agent, "system", return_value=({"cpu": 0.1}, (1, 1))), \
                mock.patch.object(agent, "dump", return_value={}), \
                mock.patch.object(agent, "classes", return_value=({}, "off")), \
                mock.patch.object(agent, "api") as api:
            agent.report_once(None)
        self.assertNotIn("latency", api.call_args[0][2])
        self.assertEqual("5", api.call_args[0][2]["system"]["agent"])

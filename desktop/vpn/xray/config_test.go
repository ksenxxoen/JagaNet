package xray

import (
	"bytes"
	"crypto/ecdh"
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"net/netip"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"testing"

	"github.com/xtls/xray-core/app/proxyman"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/proxy/vless"
	"github.com/xtls/xray-core/proxy/vless/outbound"
	"github.com/xtls/xray-core/transport/internet/finalmask/header/custom"
	"github.com/xtls/xray-core/transport/internet/reality"
	"github.com/xtls/xray-core/transport/internet/splithttp"
)

var testPBK = base64.RawURLEncoding.EncodeToString([]byte("0123456789abcdef0123456789abcdef"))

// The panel's parameters exactly as docs/ARCHITECTURE.md (#28) shows them, plus
// keys this app does not know and fields it must ignore.
var panelParams = `{
  "uuid": "6286D380-3D9C-4118-B62E-8B761A279E20",
  "variants": [
    {"transport": "tcp", "host": "entry1.example.com", "port": 443, "flow": "xtls-rprx-vision",
     "security": "reality", "sni": "entry1.example.com", "pbk": "` + testPBK + `",
     "sid": "a1b2c3d4", "fp": "firefox", "spx": "/future"},
    {"transport": "grpc", "host": "entry1.example.com", "port": 2053, "flow": "", "security": "reality",
     "sni": "entry1.example.com", "pbk": "` + testPBK + `", "sid": "a1b2c3d4", "fp": "firefox"},
    {"transport": "xhttp", "host": "entry1.example.com", "port": 8443, "flow": "",
     "security": "reality", "sni": "entry1.example.com", "pbk": "` + testPBK + `",
     "sid": "a1b2c3d4", "fp": "firefox", "path": "/secret", "mode": "auto"}
  ],
  "endpointIps": ["203.0.113.70"],
  "somethingNew": {"a": 1}
}`

func TestParseParams(t *testing.T) {
	p, err := ParseParams([]byte(panelParams))
	if err != nil {
		t.Fatal(err)
	}
	if p.UUID != "6286d380-3d9c-4118-b62e-8b761a279e20" {
		t.Fatalf("uuid %q", p.UUID)
	}
	// The gRPC variant (unknown here) is left out; order is kept: Vision, then XHTTP.
	if len(p.Variants) != 2 || p.Variants[0].Name() != "tcp:443" || p.Variants[1].Name() != "xhttp:8443" {
		t.Fatalf("variants %+v", p.Variants)
	}
	if p.Variants[1].Path != "/secret" || p.Variants[1].Mode != "auto" || p.Variants[0].Path != "" {
		t.Fatalf("xhttp fields %+v", p.Variants)
	}
	if len(p.EndpointIps) != 1 {
		t.Fatalf("endpointIps %v", p.EndpointIps)
	}
}

func TestParseParamsRejects(t *testing.T) {
	good := `"transport":"tcp","host":"h.example","port":443,"flow":"xtls-rprx-vision","security":"reality","sni":"h.example","pbk":"` + testPBK + `","sid":"ab"`
	for name, raw := range map[string]string{
		"no uuid":          `{"variants":[{` + good + `}]}`,
		"bad uuid":         `{"uuid":"nope","variants":[{` + good + `}]}`,
		"no variants":      `{"uuid":"6286d380-3d9c-4118-b62e-8b761a279e20","variants":[]}`,
		"tls, not reality": `{"uuid":"6286d380-3d9c-4118-b62e-8b761a279e20","variants":[{` + strings.Replace(good, `"reality"`, `"tls"`, 1) + `}]}`,
		"short key":        `{"uuid":"6286d380-3d9c-4118-b62e-8b761a279e20","variants":[{` + strings.Replace(good, testPBK, "abc", 1) + `}]}`,
		"odd short id":     `{"uuid":"6286d380-3d9c-4118-b62e-8b761a279e20","variants":[{` + strings.Replace(good, `"ab"`, `"abc"`, 1) + `}]}`,
		"vision on xhttp":  `{"uuid":"6286d380-3d9c-4118-b62e-8b761a279e20","variants":[{` + strings.Replace(good, `"tcp"`, `"xhttp"`, 1) + `}]}`,
		"no port":          `{"uuid":"6286d380-3d9c-4118-b62e-8b761a279e20","variants":[{` + strings.Replace(good, `443`, `0`, 1) + `}]}`,
	} {
		if _, err := ParseParams([]byte(raw)); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
	// The same variant with defaults left out: fingerprint firefox.
	p, err := ParseParams([]byte(`{"uuid":"6286d380-3d9c-4118-b62e-8b761a279e20","variants":[{` + good + `}]}`))
	if err != nil || p.Variants[0].FP != "firefox" {
		t.Fatalf("defaults: %+v %v", p, err)
	}
}

func outboundOf(t *testing.T, cfg *core.Config) (*proxyman.SenderConfig, *outbound.Config) {
	t.Helper()
	if len(cfg.Outbound) != 1 || len(cfg.Inbound) != 0 {
		t.Fatalf("%d outbounds, %d inbounds", len(cfg.Outbound), len(cfg.Inbound))
	}
	o := cfg.Outbound[0]
	s, err := o.SenderSettings.GetInstance()
	if err != nil {
		t.Fatal(err)
	}
	px, err := o.ProxySettings.GetInstance()
	if err != nil {
		t.Fatal(err)
	}
	return s.(*proxyman.SenderConfig), px.(*outbound.Config)
}

func TestBuildVision(t *testing.T) {
	p, _ := ParseParams([]byte(panelParams))
	cfg, err := Build(p.UUID, p.Variants[0], netip.MustParseAddr("203.0.113.70"))
	if err != nil {
		t.Fatal(err)
	}
	sender, vl := outboundOf(t, cfg)
	if got := vl.Vnext.Address.AsAddress().String(); got != "203.0.113.70" || vl.Vnext.Port != 443 {
		t.Fatalf("vnext %s:%d", got, vl.Vnext.Port)
	}
	acc, err := vl.Vnext.User.Account.GetInstance()
	if err != nil {
		t.Fatal(err)
	}
	a := acc.(*vless.Account)
	if a.Id != p.UUID || a.Flow != FlowVision || a.Encryption != "none" {
		t.Fatalf("account %+v", a)
	}
	ss := sender.StreamSettings
	if ss.ProtocolName != "tcp" || len(ss.SecuritySettings) != 1 {
		t.Fatalf("stream %+v", ss)
	}
	r, err := ss.SecuritySettings[0].GetInstance()
	if err != nil {
		t.Fatal(err)
	}
	rc := r.(*reality.Config)
	if rc.ServerName != "entry1.example.com" || rc.Fingerprint != "firefox" || string(rc.PublicKey) != "0123456789abcdef0123456789abcdef" ||
		len(rc.ShortId) != 8 || rc.ShortId[0] != 0xa1 || rc.ShortId[3] != 0xd4 || rc.ShortId[4] != 0 {
		t.Fatalf("reality %+v", rc)
	}
	m := sender.MultiplexSettings
	if !m.Enabled || m.Concurrency != -1 || m.XudpConcurrency <= 0 || m.XudpProxyUDP443 != "reject" {
		t.Fatalf("mux %+v", m)
	}
	// Xray itself accepts it.
	inst, err := core.New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	inst.Close()
}

func TestBuildXHTTP(t *testing.T) {
	p, _ := ParseParams([]byte(panelParams))
	cfg, err := Build(p.UUID, p.Variants[1], netip.MustParseAddr("203.0.113.70"))
	if err != nil {
		t.Fatal(err)
	}
	sender, vl := outboundOf(t, cfg)
	if vl.Vnext.Port != 8443 {
		t.Fatalf("port %d", vl.Vnext.Port)
	}
	acc, _ := vl.Vnext.User.Account.GetInstance()
	if acc.(*vless.Account).Flow != "" {
		t.Fatal("flow on xhttp")
	}
	ss := sender.StreamSettings
	if ss.ProtocolName != "splithttp" || len(ss.TransportSettings) != 1 {
		t.Fatalf("stream %+v", ss)
	}
	x, err := ss.TransportSettings[0].Settings.GetInstance()
	if err != nil {
		t.Fatal(err)
	}
	xc := x.(*splithttp.Config)
	if xc.Path != "/secret" || xc.Mode != "auto" || xc.Host != "" {
		t.Fatalf("xhttp %+v", xc)
	}
	inst, err := core.New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	inst.Close()
}

func TestBuildEncryption(t *testing.T) {
	k, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	pub := base64.RawURLEncoding.EncodeToString(k.PublicKey().Bytes())
	enc := "mlkem768x25519plus.native.0rtt." + pub
	raw := `{
	  "uuid": "6286d380-3d9c-4118-b62e-8b761a279e20",
	  "variants": [{"transport":"tcp","host":"enc.example.com","port":443,"flow":"xtls-rprx-vision",
	    "security":"none","encryption":"` + enc + `","sni":"ignored","pbk":"` + testPBK + `","sid":"ab","fp":"firefox"}]
	}`
	p, err := ParseParams([]byte(raw))
	if err != nil {
		t.Fatal(err)
	}
	cfg, err := Build(p.UUID, p.Variants[0], netip.MustParseAddr("203.0.113.70"))
	if err != nil {
		t.Fatal(err)
	}
	sender, vl := outboundOf(t, cfg)
	acc, err := vl.Vnext.User.Account.GetInstance()
	if err != nil {
		t.Fatal(err)
	}
	a := acc.(*vless.Account)
	if a.Encryption != pub || a.Flow != FlowVision || a.Seconds != 1 || a.XorMode != 0 {
		t.Fatalf("account %+v", a)
	}
	ss := sender.StreamSettings
	if ss.ProtocolName != "tcp" || ss.SecurityType != "" || len(ss.SecuritySettings) != 0 {
		t.Fatalf("stream security %q %+v", ss.SecurityType, ss.SecuritySettings)
	}
	inst, err := core.New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	inst.Close()

	// A prefix the panel accepts but this core's loader does not.
	p.Variants[0].Encryption = "x25519." + pub
	if _, err := Build(p.UUID, p.Variants[0], netip.MustParseAddr("203.0.113.70")); err == nil {
		t.Fatal("x25519 prefix accepted by this core")
	}
}

// mqttFinalMask is an Xray finalmask object: a TCP header-custom that sends an
// MQTT CONNECT (random 12-byte client id) and expects CONNACK. Xray 26.10.29
// reads it as streamSettings.finalmask (infra/conf/transport_internet.go).
const mqttFinalMask = `{"tcp":[{"type":"header-custom","settings":{"clients":[[{"delay":0,"type":"hex","packet":"101800044d51545404020000000c"},{"delay":0,"type":"array","rand":12,"randRange":"97-122"}]],"servers":[[{"delay":0,"type":"hex","packet":"20020000"}]]}}]}`

func TestBuildFinalMask(t *testing.T) {
	k, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	pub := base64.RawURLEncoding.EncodeToString(k.PublicKey().Bytes())
	enc := "mlkem768x25519plus.native.0rtt." + pub
	raw := `{
	  "uuid": "6286d380-3d9c-4118-b62e-8b761a279e20",
	  "variants": [{"transport":"tcp","host":"enc.example.com","port":443,"flow":"xtls-rprx-vision",
	    "security":"none","encryption":"` + enc + `","finalmask":` + mqttFinalMask + `}]
	}`
	p, err := ParseParams([]byte(raw))
	if err != nil {
		t.Fatal(err)
	}
	cfg, err := Build(p.UUID, p.Variants[0], netip.MustParseAddr("203.0.113.70"))
	if err != nil {
		t.Fatal(err)
	}
	sender, _ := outboundOf(t, cfg)
	ss := sender.StreamSettings
	if ss.SecurityType != "" || len(ss.Tcpmasks) != 1 {
		t.Fatalf("masks %d security %q", len(ss.Tcpmasks), ss.SecurityType)
	}
	inst, err := ss.Tcpmasks[0].GetInstance()
	if err != nil {
		t.Fatal(err)
	}
	tcp := inst.(*custom.TCPConfig)
	if len(tcp.Clients) != 1 || len(tcp.Clients[0].Sequence) != 2 || len(tcp.Servers) != 1 {
		t.Fatalf("sequences clients=%d servers=%d", len(tcp.Clients), len(tcp.Servers))
	}
	want, _ := hex.DecodeString("101800044d51545404020000000c")
	item := tcp.Clients[0].Sequence[0]
	if !bytes.Equal(item.Packet, want) {
		t.Fatalf("connect packet %x", item.Packet)
	}
	randItem := tcp.Clients[0].Sequence[1]
	if randItem.Rand != 12 || randItem.RandMin != 97 || randItem.RandMax != 122 {
		t.Fatalf("client id %+v", randItem)
	}
	ack, _ := hex.DecodeString("20020000")
	if !bytes.Equal(tcp.Servers[0].Sequence[0].Packet, ack) {
		t.Fatalf("connack %x", tcp.Servers[0].Sequence[0].Packet)
	}
	instCore, err := core.New(cfg)
	if err != nil {
		t.Fatal(err)
	}
	instCore.Close()

	p.Variants[0].FinalMask = `{"tcp":[{"type":"no-such","settings":{}}]}`
	if _, err := Build(p.UUID, p.Variants[0], netip.MustParseAddr("203.0.113.70")); err == nil {
		t.Fatal("unknown finalmask type accepted")
	}
}

// TestFinalMaskXrayBinary runs the node Xray (26.10.29) on a client config whose
// streamSettings.finalmask is the object the panel puts there. Skipped unless
// BOOP_XRAY_BIN is set; CI sets it for ./vpn/xray.
func TestFinalMaskXrayBinary(t *testing.T) {
	bin := os.Getenv("BOOP_XRAY_BIN")
	if bin == "" {
		if os.Getenv("BOOP_XRAY_REQUIRED") != "" {
			t.Fatal("BOOP_XRAY_REQUIRED is set but BOOP_XRAY_BIN is not")
		}
		t.Skip("BOOP_XRAY_BIN is not set")
	}
	k, err := ecdh.X25519().GenerateKey(rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	pub := base64.RawURLEncoding.EncodeToString(k.PublicKey().Bytes())
	var fm any
	if err := json.Unmarshal([]byte(mqttFinalMask), &fm); err != nil {
		t.Fatal(err)
	}
	cfg := map[string]any{
		"log": map[string]any{"loglevel": "warning"},
		"inbounds": []any{map[string]any{
			"listen": "127.0.0.1", "port": 10808, "protocol": "socks",
			"settings": map[string]any{"udp": true},
		}},
		"outbounds": []any{map[string]any{
			"protocol": "vless",
			"settings": map[string]any{"vnext": []any{map[string]any{
				"address": "127.0.0.1", "port": 443,
				"users": []any{map[string]any{
					"id":         "6286d380-3d9c-4118-b62e-8b761a279e20",
					"encryption": "mlkem768x25519plus.native.0rtt." + pub,
					"flow":       "xtls-rprx-vision",
				}},
			}}},
			"streamSettings": map[string]any{
				"network": "tcp", "security": "none", "finalmask": fm,
			},
		}},
	}
	body, err := json.Marshal(cfg)
	if err != nil {
		t.Fatal(err)
	}
	dir := t.TempDir()
	path := filepath.Join(dir, "config.json")
	if err := os.WriteFile(path, body, 0o600); err != nil {
		t.Fatal(err)
	}
	out, err := exec.Command(bin, "run", "-test", "-c", path).CombinedOutput()
	if err != nil {
		t.Fatalf("xray run -test: %v\n%s", err, out)
	}
	if !bytes.Contains(out, []byte("Configuration OK")) {
		t.Fatalf("output:\n%s", out)
	}
}

func TestBuildRefuses(t *testing.T) {
	p, _ := ParseParams([]byte(panelParams))
	v := p.Variants[0]
	if _, err := Build(p.UUID, v, netip.Addr{}); err == nil {
		t.Error("no address accepted")
	}
	v.FP = "netscape"
	if _, err := Build(p.UUID, v, netip.MustParseAddr("203.0.113.70")); err == nil {
		t.Error("unknown fingerprint accepted")
	}
}

func TestBuildDirect(t *testing.T) {
	p, err := ParseParams([]byte(panelParams))
	if err != nil {
		t.Fatal(err)
	}
	addr := netip.MustParseAddr("203.0.113.70")

	// Nothing to send around: the config is the same as always (one outbound, no router).
	plain, err := Build(p.UUID, p.Variants[0], addr)
	if err != nil {
		t.Fatal(err)
	}
	for _, d := range []*Direct{nil, {}, {Prefixes: nil, Domains: []string{}}} {
		c, err := BuildDirect(p.UUID, p.Variants[0], addr, d)
		if err != nil {
			t.Fatal(err)
		}
		if len(c.Outbound) != 1 || len(c.App) != len(plain.App) || c.Outbound[0].Tag != OutboundTag {
			t.Fatalf("empty Direct changed the config: %d outbounds, %d apps", len(c.Outbound), len(c.App))
		}
	}

	d := &Direct{
		Prefixes: []netip.Prefix{netip.MustParsePrefix("192.168.0.0/16"), netip.MustParsePrefix("fe80::/10")},
		Domains:  []string{"shop.example.com"},
	}
	c, err := BuildDirect(p.UUID, p.Variants[0], addr, d)
	if err != nil {
		t.Fatal(err)
	}
	// The node stays the first outbound (the default); the direct one follows.
	if len(c.Outbound) != 2 || c.Outbound[0].Tag != OutboundTag || c.Outbound[1].Tag != DirectTag {
		t.Fatalf("outbounds %+v", c.Outbound)
	}
	if len(c.App) != len(plain.App)+1 {
		t.Fatalf("no router in the config: %d apps", len(c.App))
	}
	rc := d.routing()
	if len(rc.Rule) != 1 || rc.Rule[0].GetTag() != DirectTag || len(rc.Rule[0].Ip) != 2 || len(rc.Rule[0].Domain) != 1 {
		t.Fatalf("routing %+v", rc)
	}
	if rc.DomainStrategy != 0 {
		t.Fatalf("a rule must not resolve names: strategy %v", rc.DomainStrategy)
	}
	if _, err := core.New(c); err != nil {
		t.Fatalf("Xray refuses the config: %v", err)
	}
	if !d.Sniffs() || (&Direct{Prefixes: d.Prefixes}).Sniffs() {
		t.Fatal("Sniffs")
	}
	if !d.Equal(&Direct{Prefixes: d.Prefixes, Domains: []string{"shop.example.com"}}) || d.Equal(&Direct{}) || !(*Direct)(nil).Equal(&Direct{}) {
		t.Fatal("Equal")
	}
}

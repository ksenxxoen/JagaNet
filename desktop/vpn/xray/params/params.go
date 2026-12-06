// Package params is the panel's VLESS+Reality parameters and their checks. It
// links no Xray-core, so the window (Boop.exe) can read and carry them without
// the engine; package xray (the engine, in BoopService.exe and boop-helper)
// aliases these types and installs the exact fingerprint check.
package params

import (
	"bytes"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"regexp"
	"strings"
)

// Transports and the flow, as the panel names them (shared Vless in the server's code).
const (
	TransportTCP   = "tcp"
	TransportXHTTP = "xhttp"
	FlowVision     = "xtls-rprx-vision"
)

// Params is TunnelConfig.params for protocol "vless". Unknown keys are ignored.
type Params struct {
	UUID     string    `json:"uuid"`
	Variants []Variant `json:"variants"`
	// EndpointIps is the node's address as it registered, a hint when DNS fails.
	EndpointIps []string `json:"endpointIps,omitempty"`
}

// Variant is one way to reach the node, tried in the panel's order.
type Variant struct {
	Transport  string        `json:"transport"` // "tcp" or "xhttp"
	Host       string        `json:"host"`
	Port       int           `json:"port"`
	Flow       string        `json:"flow"` // "xtls-rprx-vision" or ""
	Security   string        `json:"security"`
	SNI        string        `json:"sni"`
	PBK        string        `json:"pbk"` // Reality public key, base64url
	SID        string        `json:"sid"` // Reality short id, hex
	FP         string        `json:"fp"`  // uTLS fingerprint
	Path       string        `json:"path,omitempty"`
	Mode       string        `json:"mode,omitempty"`
	Encryption string        `json:"encryption,omitempty"` // "none", or a VLESS Encryption client string
	FinalMask  FinalMaskJSON `json:"finalmask,omitempty"`  // Xray streamSettings.finalmask; only with security "none"
}

// FinalMaskJSON is an Xray finalmask object kept as its JSON text, so Variant
// stays comparable (a slice field would not). Unmarshal accepts any JSON value;
// normalize refuses one that is not an object, and one bad variant is skipped.
type FinalMaskJSON string

func (f *FinalMaskJSON) UnmarshalJSON(b []byte) error {
	b = bytes.TrimSpace(b)
	if len(b) == 0 || bytes.Equal(b, []byte("null")) {
		*f = ""
		return nil
	}
	*f = FinalMaskJSON(b)
	return nil
}

func (f FinalMaskJSON) MarshalJSON() ([]byte, error) {
	if f == "" {
		return []byte("null"), nil
	}
	return []byte(f), nil
}

// Name is how the log calls a variant: "tcp:443" or "xhttp:8443". No secrets.
func (v Variant) Name() string { return fmt.Sprintf("%s:%d", v.Transport, v.Port) }

// FingerprintOK says whether a uTLS fingerprint name is usable. Package xray
// replaces it with Xray-core's own table (the final word, in the service); this
// one, for a process without the engine, knows the presets and the versioned
// «hello…» names and refuses the unsafe ones.
var FingerprintOK = func(name string) bool {
	switch name {
	case "chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq":
		return true
	case "", "unsafe", "hellogolang", "random", "randomized", "randomizednoalpn":
		return false
	}
	return strings.HasPrefix(name, "hello") && len(name) > len("hello")
}

var uuidRe = regexp.MustCompile(`^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$`)

// ParseParams reads and checks the panel's parameters. A variant this app cannot
// use (a transport from a newer panel, a broken key) is left out; it is an error
// only when none is left.
func ParseParams(raw json.RawMessage) (Params, error) {
	var p Params
	if err := json.Unmarshal(raw, &p); err != nil {
		return Params{}, fmt.Errorf("vless params: %w", err)
	}
	// Strictly a UUID: Xray would also take any short string and hash it into one.
	id := strings.ToLower(strings.TrimSpace(p.UUID))
	if !uuidRe.MatchString(id) {
		return Params{}, errors.New("vless params: bad uuid")
	}
	p.UUID = id
	var ok []Variant
	var why []string
	for _, v := range p.Variants {
		v, err := v.normalize()
		if err != nil {
			why = append(why, err.Error())
			continue
		}
		ok = append(ok, v)
	}
	if len(ok) == 0 {
		if len(why) == 0 {
			return Params{}, errors.New("vless params: no variants")
		}
		return Params{}, fmt.Errorf("vless params: no usable variant (%s)", strings.Join(why, "; "))
	}
	p.Variants = ok
	return p, nil
}

func (v Variant) normalize() (Variant, error) {
	v.Transport = strings.ToLower(strings.TrimSpace(v.Transport))
	v.Host = strings.Trim(strings.TrimSpace(v.Host), "[]")
	v.Security = strings.ToLower(strings.TrimSpace(v.Security))
	v.FP = strings.ToLower(strings.TrimSpace(v.FP))
	v.SID = strings.ToLower(strings.TrimSpace(v.SID))
	v.PBK = strings.TrimSpace(v.PBK)
	v.SNI = strings.TrimSpace(v.SNI)
	v.Encryption = strings.TrimSpace(v.Encryption)
	if err := v.cleanFinalMask(); err != nil {
		return v, err
	}
	switch v.Transport {
	case TransportTCP:
		v.Path, v.Mode = "", ""
	case TransportXHTTP:
		if v.Path == "" {
			v.Path = "/"
		}
		switch v.Mode {
		case "":
			v.Mode = "auto"
		case "auto", "packet-up", "stream-up", "stream-one":
		default:
			return v, fmt.Errorf("%s: mode %q", v.Name(), v.Mode)
		}
	default:
		return v, fmt.Errorf("transport %q", v.Transport)
	}
	switch v.Flow {
	case "":
	case FlowVision:
		if v.Transport != TransportTCP {
			return v, fmt.Errorf("%s: vision needs tcp", v.Name())
		}
	default:
		return v, fmt.Errorf("%s: flow %q", v.Name(), v.Flow)
	}
	if v.Host == "" || v.Port <= 0 || v.Port > 65535 {
		return v, fmt.Errorf("%s: no address", v.Name())
	}
	switch v.Security {
	case "none":
		// VLESS Encryption, no TLS: TCP only, and no Reality fields.
		if v.Transport != TransportTCP {
			return v, fmt.Errorf("%s: encryption needs tcp", v.Name())
		}
		if !clientEncryptionOK(v.Encryption) {
			return v, fmt.Errorf("%s: encryption", v.Name())
		}
		v.SNI, v.PBK, v.SID, v.FP = "", "", "", ""
		return v, nil
	case "reality":
		if v.FinalMask != "" {
			return v, fmt.Errorf("%s: finalmask", v.Name())
		}
	default:
		return v, fmt.Errorf("%s: security %q", v.Name(), v.Security)
	}
	if v.Encryption == "" {
		v.Encryption = "none"
	}
	if v.FP == "" {
		v.FP = "firefox"
	}
	if v.SNI == "" {
		return v, fmt.Errorf("%s: no sni", v.Name())
	}
	if k, err := base64.RawURLEncoding.DecodeString(v.PBK); err != nil || len(k) != 32 {
		return v, fmt.Errorf("%s: bad public key", v.Name())
	}
	if !FingerprintOK(v.FP) {
		return v, fmt.Errorf("%s: fingerprint %q", v.Name(), v.FP)
	}
	if _, err := ShortID(v.SID); err != nil {
		return v, fmt.Errorf("%s: bad short id", v.Name())
	}
	return v, nil
}

// cleanFinalMask keeps a JSON object and drops null. Anything else is refused.
// finalmask is only allowed with security "none"; the caller checks that.
func (v *Variant) cleanFinalMask() error {
	raw := bytes.TrimSpace([]byte(v.FinalMask))
	if len(raw) == 0 || bytes.Equal(raw, []byte("null")) {
		v.FinalMask = ""
		return nil
	}
	if !jsonObject(raw) {
		return fmt.Errorf("%s: finalmask", v.Name())
	}
	v.FinalMask = FinalMaskJSON(raw)
	return nil
}

func jsonObject(raw []byte) bool {
	if len(raw) == 0 || raw[0] != '{' {
		return false
	}
	var obj map[string]json.RawMessage
	return json.Unmarshal(raw, &obj) == nil
}

// clientEncryptionOK is the panel's check: a client string from `xray vlessenc`,
// starting with one of the two prefixes and containing no whitespace.
func clientEncryptionOK(s string) bool {
	if s == "" || len(s) > 8192 {
		return false
	}
	for _, r := range s {
		if r <= ' ' || r >= 0x7f {
			return false
		}
	}
	rest, ok := strings.CutPrefix(s, "mlkem768x25519plus.")
	if !ok {
		rest, ok = strings.CutPrefix(s, "x25519.")
	}
	return ok && rest != ""
}

// ShortID is Reality's 8-byte short id from up to 16 hex digits (shorter ones are
// padded with zeros on the right, as Xray does).
func ShortID(s string) ([]byte, error) {
	if len(s) > 16 || len(s)%2 != 0 {
		return nil, errors.New("bad short id")
	}
	b := make([]byte, 8)
	if _, err := hex.Decode(b, []byte(s)); err != nil {
		return nil, err
	}
	return b, nil
}

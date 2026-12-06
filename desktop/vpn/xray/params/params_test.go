package params

import (
	"encoding/json"
	"strings"
	"testing"
)

const goodKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"

func raw(fp string) json.RawMessage {
	return json.RawMessage(`{"uuid":"123e4567-e89b-12d3-a456-426614174000","variants":[{"transport":"tcp","host":"n.example","port":443,"flow":"xtls-rprx-vision","security":"reality","sni":"s.example","pbk":"` + goodKey + `","sid":"ab","fp":"` + fp + `"}]}`)
}

func TestParse(t *testing.T) {
	p, err := ParseParams(raw("chrome"))
	if err != nil || len(p.Variants) != 1 || p.Variants[0].FP != "chrome" {
		t.Fatalf("%+v %v", p, err)
	}
	if p, err = ParseParams(raw("")); err != nil || p.Variants[0].FP != "firefox" {
		t.Fatalf("default fingerprint: %+v %v", p, err)
	}
	for _, fp := range []string{"unsafe", "hellogolang", "random", "nonsense"} {
		if _, err := ParseParams(raw(fp)); err == nil || !strings.Contains(err.Error(), "fingerprint") {
			t.Errorf("%s accepted: %v", fp, err)
		}
	}
	if _, err := ParseParams(json.RawMessage(`{"uuid":"x","variants":[]}`)); err == nil {
		t.Error("bad uuid accepted")
	}
}

func TestParseEncryption(t *testing.T) {
	const id = "123e4567-e89b-12d3-a456-426614174000"
	enc := "mlkem768x25519plus.native.0rtt.placeholder"
	raw := func(v string) json.RawMessage {
		return json.RawMessage(`{"uuid":"` + id + `","variants":[` + v + `]}`)
	}
	good := `{"transport":"tcp","host":"n.example","port":443,"flow":"xtls-rprx-vision","security":"none","encryption":"` + enc + `","pbk":"` + goodKey + `","sni":"s.example","fp":"chrome","sid":"ab"}`
	p, err := ParseParams(raw(good))
	if err != nil {
		t.Fatal(err)
	}
	v := p.Variants[0]
	if v.Security != "none" || v.Encryption != enc || v.Flow != "xtls-rprx-vision" || v.PBK != "" || v.SNI != "" || v.FP != "" || v.SID != "" {
		t.Fatalf("%+v", v)
	}
	x := strings.Replace(good, enc, "x25519.placeholder", 1)
	if _, err := ParseParams(raw(x)); err != nil {
		t.Fatal(err)
	}
	for _, bad := range []string{
		strings.Replace(good, `"none"`, `"tls"`, 1),
		strings.Replace(good, enc, "none", 1),
		strings.Replace(good, `"tcp"`, `"xhttp"`, 1),
		strings.Replace(good, enc, "mlkem768x25519plus.", 1),
	} {
		if _, err := ParseParams(raw(bad)); err == nil {
			t.Errorf("accepted %s", bad)
		}
	}
}

func TestParseFinalMask(t *testing.T) {
	const id = "123e4567-e89b-12d3-a456-426614174000"
	const enc = "mlkem768x25519plus.native.0rtt.placeholder"
	const fm = `{"tcp":[{"type":"header-custom","settings":{"clients":[[{"delay":0,"type":"hex","packet":"101800044d51545404020000000c"},{"delay":0,"type":"array","rand":12,"randRange":"97-122"}]],"servers":[[{"delay":0,"type":"hex","packet":"20020000"}]]}}]}`
	raw := func(v string) json.RawMessage {
		return json.RawMessage(`{"uuid":"` + id + `","variants":[` + v + `]}`)
	}
	good := `{"transport":"tcp","host":"n.example","port":443,"flow":"xtls-rprx-vision","security":"none","encryption":"` + enc + `","finalmask":` + fm + `}`
	p, err := ParseParams(raw(good))
	if err != nil {
		t.Fatal(err)
	}
	if string(p.Variants[0].FinalMask) != fm || p.Variants[0].Security != "none" {
		t.Fatalf("%+v", p.Variants[0])
	}
	reality := `{"transport":"tcp","host":"n.example","port":443,"flow":"xtls-rprx-vision","security":"reality","sni":"s.example","pbk":"` + goodKey + `","sid":"ab","fp":"chrome","finalmask":` + fm + `}`
	if _, err := ParseParams(raw(reality)); err == nil || !strings.Contains(err.Error(), "finalmask") {
		t.Fatalf("reality+finalmask: %v", err)
	}
	for _, bad := range []string{`[]`, `"nope"`, `1`} {
		v := strings.Replace(good, fm, bad, 1)
		if _, err := ParseParams(raw(v)); err == nil || !strings.Contains(err.Error(), "finalmask") {
			t.Errorf("finalmask %s: %v", bad, err)
		}
	}
}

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

//go:build windows

// Package engine is the Windows tunnel: the Wintun adapter with AmneziaWG or
// VLESS (Xray-core) behind it, routes and the WFP kill switch. Only the service
// (BoopService.exe) links it; the window talks to the service and does not.
package engine

import (
	"fmt"
	"log"
	"net"
	"net/netip"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/amnezia-vpn/amneziawg-go/v3/conn"
	"github.com/amnezia-vpn/amneziawg-go/v3/device"
	"github.com/amnezia-vpn/amneziawg-go/v3/tun"
	"github.com/amnezia-vpn/amneziawg-windows/v3/tunnel/winipcfg"
	"github.com/ksenxxoen/JagaNet/desktop/vpn"
	"github.com/ksenxxoen/JagaNet/desktop/vpn/firewall"
	"github.com/ksenxxoen/JagaNet/desktop/vpn/xray"
	"golang.org/x/sys/windows"
)

const adapterName = "Boop"

// A fixed GUID, so Windows reuses one adapter and one network profile.
var adapterGUID = windows.GUID{Data1: 0x6f1c2b7e, Data2: 0x8d4a, Data3: 0x4b5f, Data4: [8]byte{0x9a, 0x3e, 0x1b, 0x6c, 0x2d, 0x7f, 0x40, 0x55}}

type winTunnel struct {
	mu   sync.Mutex
	dev  *device.Device // AmneziaWG
	vl   *xray.Engine   // or VLESS: Xray-core
	ns   *xray.Stack    // and the netstack between the adapter and it
	nt   *tun.NativeTun
	luid winipcfg.LUID
	cbs  []winipcfg.ChangeCallback
	cur  *vpn.Config
}

func New() (vpn.Tunnel, error) {
	// Every socket Xray opens (to the VLESS node) is bound to the physical
	// network like AmneziaWG's, so it never loops into the adapter; the
	// firewall lets this program's own traffic out (permitWireGuardService).
	if err := xray.SetSocketControl(vpn.SocketControl); err != nil {
		return nil, err
	}
	xray.SetLog(log.Printf)
	return &winTunnel{}, nil
}

func (w *winTunnel) Apply(c *vpn.Config) error {
	w.mu.Lock()
	defer w.mu.Unlock()
	if w.dev != nil || w.vl != nil {
		if (c.Vless != nil) != (w.vl != nil) {
			// From AmneziaWG to VLESS or back: a new adapter for the other engine.
			log.Printf("vpn: changing protocol")
			w.down()
		}
	}
	if w.dev == nil && w.vl == nil {
		up := w.up
		if c.Vless != nil {
			up = w.upVless
		}
		if err := up(c); err != nil {
			w.down()
			return err
		}
		w.cur = c
		return nil
	}
	if c.Vless != nil {
		// In place: new parameters for the same engine; the adapter and routes stay.
		if err := w.vl.Update(c.Vless.Params, c.Vless.Addrs); err != nil {
			return err
		}
		if err := w.applySplit(c); err != nil {
			return err
		}
		w.cur = c
		return nil
	}
	// In place: same adapter, same routes, only what changed.
	uapi, err := configUAPI(c)
	if err != nil {
		return err
	}
	if err := w.dev.IpcSet(uapi); err != nil {
		return err
	}
	if c.Address != w.cur.Address {
		if err := w.luid.SetIPAddressesForFamily(windows.AF_INET, []net.IPNet{ipnet(c.Address)}); err != nil {
			return err
		}
	}
	if !slices.Equal(c.DNS, w.cur.DNS) {
		if err := w.luid.SetDNS(windows.AF_INET, ips(c.DNS), nil); err != nil {
			return err
		}
		firewall.DisableFirewall()
		if err := firewall.EnableFirewall(uint64(w.luid), false, ips(c.DNS)); err != nil {
			log.Printf("vpn: firewall: %v", err)
		}
		// The new firewall has no permits yet: put them back whatever changed.
		if err := w.permitSplit(c); err != nil {
			return err
		}
	}
	if err := w.applySplit(c); err != nil {
		return err
	}
	if c.MTU != w.cur.MTU && c.MTU > 0 {
		if ipif, err := w.luid.IPInterface(windows.AF_INET); err == nil {
			ipif.NLMTU = uint32(c.MTU)
			_ = ipif.Set()
			w.nt.ForceMTU(c.MTU)
		}
	}
	w.cur = c
	return nil
}

func (w *winTunnel) up(c *vpn.Config) error {
	mtu := c.MTU
	if mtu <= 0 {
		mtu = 1280
	}
	t, err := tun.CreateTUNWithRequestedGUID(adapterName, &adapterGUID, mtu)
	if err != nil {
		return fmt.Errorf("adapter: %w", err)
	}
	w.nt = t.(*tun.NativeTun)
	w.luid = winipcfg.LUID(w.nt.LUID())

	// Nothing leaves outside the tunnel from here on, apart from this app's own sockets.
	firewall.DisableFirewall()
	// Without it the VPN still works, only without the leak protection: better than no VPN.
	if err := firewall.EnableFirewall(uint64(w.luid), false, ips(c.DNS)); err != nil {
		log.Printf("vpn: firewall: %v", err)
	}
	if err := w.permitSplit(c); err != nil {
		return err
	}
	uapi, err := configUAPI(c)
	if err != nil {
		return err
	}

	bind := conn.NewDefaultBind()
	w.dev = device.NewDevice(t, bind, &device.Logger{Verbosef: device.DiscardLogf, Errorf: log.Printf})
	if err := w.dev.IpcSet(uapi); err != nil {
		return fmt.Errorf("settings: %w", err)
	}
	if err := w.dev.Up(); err != nil {
		return fmt.Errorf("up: %w", err)
	}
	// The sockets exist only now. Bind them to the real network before the tunnel takes the default route.
	if binder, ok := bind.(conn.BindSocketToInterface); ok {
		for _, fam := range []winipcfg.AddressFamily{windows.AF_INET, windows.AF_INET6} {
			cbs, err := monitorDefaultRoutes(fam, binder, w.luid)
			if err != nil {
				if fam == windows.AF_INET {
					return fmt.Errorf("bind: %w", err)
				}
				log.Printf("vpn: no IPv6 socket to bind: %v", err)
				continue
			}
			w.cbs = append(w.cbs, cbs...)
		}
	}

	if err := w.luid.SetIPAddressesForFamily(windows.AF_INET, []net.IPNet{ipnet(c.Address)}); err != nil {
		return err
	}
	if err := w.setRoutes(c); err != nil {
		return err
	}
	ipif, err := w.luid.IPInterface(windows.AF_INET)
	if err != nil {
		return err
	}
	ipif.UseAutomaticMetric = false
	ipif.Metric = 0
	ipif.NLMTU = uint32(mtu)
	if err := ipif.Set(); err != nil {
		return err
	}
	w.nt.ForceMTU(mtu)
	if err := w.luid.SetDNS(windows.AF_INET, ips(c.DNS), nil); err != nil {
		return fmt.Errorf("dns: %w", err)
	}
	return nil
}

// upVless brings up the adapter for a VLESS node: the same adapter, firewall
// (kill switch, IPv6 blocked, DNS only to the tunnel's servers), default route
// and DNS as AmneziaWG, with Xray-core and a netstack behind it instead of the
// WireGuard device. Only IPv4 is routed into the adapter; IPv6 has no route
// there and the firewall drops it outside.
func (w *winTunnel) upVless(c *vpn.Config) error {
	mtu := c.MTU
	if mtu <= 0 {
		mtu = vpn.VlessMTU
	}
	t, err := tun.CreateTUNWithRequestedGUID(adapterName, &adapterGUID, mtu)
	if err != nil {
		return fmt.Errorf("adapter: %w", err)
	}
	w.nt = t.(*tun.NativeTun)
	w.luid = winipcfg.LUID(w.nt.LUID())

	firewall.DisableFirewall()
	if err := firewall.EnableFirewall(uint64(w.luid), false, ips(c.DNS)); err != nil {
		log.Printf("vpn: firewall: %v", err)
	}
	if err := w.permitSplit(c); err != nil {
		return err
	}
	// Find the physical network before the default route moves to the adapter;
	// SocketControl binds Xray's sockets to it from then on.
	for _, fam := range []winipcfg.AddressFamily{windows.AF_INET, windows.AF_INET6} {
		cbs, err := monitorDefaultRoutes(fam, noBind{}, w.luid)
		if err != nil {
			if fam == windows.AF_INET {
				return fmt.Errorf("bind: %w", err)
			}
			log.Printf("vpn: no IPv6 route to follow: %v", err)
			continue
		}
		w.cbs = append(w.cbs, cbs...)
	}

	eng, err := xray.NewEngine(c.Vless.Params, c.Vless.Addrs, xray.Options{Logf: log.Printf, Direct: direct(c)})
	if err != nil {
		return err
	}
	if err := eng.Start(); err != nil {
		return err
	}
	w.vl = eng
	ns, err := xray.NewStack(w.nt, mtu, eng, log.Printf)
	if err != nil {
		return err
	}
	w.ns = ns

	if err := w.luid.SetIPAddressesForFamily(windows.AF_INET, []net.IPNet{ipnet(c.Address)}); err != nil {
		return err
	}
	if err := w.setRoutes(c); err != nil {
		return err
	}
	ipif, err := w.luid.IPInterface(windows.AF_INET)
	if err != nil {
		return err
	}
	ipif.UseAutomaticMetric = false
	ipif.Metric = 0
	ipif.NLMTU = uint32(mtu)
	if err := ipif.Set(); err != nil {
		return err
	}
	w.nt.ForceMTU(mtu)
	if err := w.luid.SetDNS(windows.AF_INET, ips(c.DNS), nil); err != nil {
		return fmt.Errorf("dns: %w", err)
	}
	return nil
}

// configUAPI is the AmneziaWG config to give the device: the panel's, with the
// excluded ranges taken out of the peer's AllowedIPs. Nothing else is touched.
func configUAPI(c *vpn.Config) (string, error) {
	if c.Split.Empty() {
		return c.UAPI, nil
	}
	return vpn.SplitUAPI(c.UAPI, c.Excluded())
}

// setRoutes gives the adapter its IPv4 routes: the default one, or for
// AmneziaWG the default minus the excluded ranges.
func (w *winTunnel) setRoutes(c *vpn.Config) error {
	routes, err := vpn.TunnelRoutes(c)
	if err != nil {
		return err
	}
	data := make([]*winipcfg.RouteData, 0, len(routes))
	for _, p := range routes {
		a := p.Addr().As4()
		data = append(data, &winipcfg.RouteData{
			Destination: net.IPNet{IP: a[:], Mask: net.CIDRMask(p.Bits(), 32)},
			NextHop:     net.IPv4zero.To4(),
		})
	}
	if !c.Split.Empty() {
		log.Printf("vpn: split tunnel: lan=%v home=%v custom=%d domains=%d resolved=%d, %d routes", c.Split.LAN, c.Split.Home,
			len(c.Split.Custom), len(c.Split.Domains), len(c.Split.Resolved), len(data))
	}
	return w.luid.SetRoutesForFamily(windows.AF_INET, data)
}

// permitSplit tells the kill switch which destinations may leave outside the
// tunnel. Without exclusions there are none, as before.
func (w *winTunnel) permitSplit(c *vpn.Config) error {
	ps := vpn.PermitPrefixes(c)
	if len(ps) == 0 && c.Split.Empty() {
		return nil
	}
	if err := firewall.PermitRemote(ps); err != nil {
		// The firewall stays up and blocks more, not less: the exceptions do not work until the next connect.
		log.Printf("vpn: split tunnel permits: %v", err)
	}
	return nil
}

// applySplit moves a running tunnel to a changed split-tunnel setting in place:
// routes (AmneziaWG) or Xray's routing (VLESS), and the kill switch's permits
// in one transaction, so the kill switch is never lifted meanwhile.
func (w *winTunnel) applySplit(c *vpn.Config) error {
	if c.Split.Equal(w.cur.Split) {
		return nil
	}
	if c.Vless != nil {
		if err := w.vl.SetDirect(direct(c)); err != nil {
			return err
		}
	} else if err := w.setRoutes(c); err != nil {
		return err
	}
	return w.permitSplit(c)
}

// noBind is for monitorDefaultRoutes when there is no WireGuard socket to bind:
// it only keeps physical4/physical6 up to date for SocketControl.
type noBind struct{}

func (noBind) BindSocketToInterface4(uint32, bool) error { return nil }
func (noBind) BindSocketToInterface6(uint32, bool) error { return nil }

func (w *winTunnel) Down() {
	w.mu.Lock()
	defer w.mu.Unlock()
	w.down()
}

func (w *winTunnel) down() {
	for _, cb := range w.cbs {
		_ = cb.Unregister()
	}
	w.cbs = nil
	switch {
	case w.dev != nil:
		w.dev.Close() // closes the adapter too
	case w.nt != nil:
		w.nt.Close() // first: it unblocks the netstack's reader
	}
	if w.ns != nil {
		w.ns.Close()
	}
	if w.vl != nil {
		w.vl.Close()
	}
	w.dev, w.vl, w.ns, w.nt, w.cur = nil, nil, nil, nil, nil
	firewall.DisableFirewall()
	vpn.SetPhysical(0, 0)
}

func (w *winTunnel) Up() bool {
	w.mu.Lock()
	defer w.mu.Unlock()
	return w.dev != nil || w.vl != nil
}

func (w *winTunnel) Stats() vpn.Stats {
	w.mu.Lock()
	dev, vl := w.dev, w.vl
	w.mu.Unlock()
	var s vpn.Stats
	if vl != nil {
		s.Rx, s.Tx, s.Handshake = vl.Stats()
		return s
	}
	if dev == nil {
		return s
	}
	out, err := dev.IpcGet()
	if err != nil {
		return s
	}
	var sec, nsec int64
	for _, line := range strings.Split(out, "\n") {
		k, v, _ := strings.Cut(line, "=")
		n, _ := strconv.ParseInt(v, 10, 64)
		switch k {
		case "rx_bytes":
			s.Rx += uint64(n)
		case "tx_bytes":
			s.Tx += uint64(n)
		case "last_handshake_time_sec":
			sec = n
		case "last_handshake_time_nsec":
			nsec = n
		}
	}
	if sec > 0 {
		s.Handshake = time.Unix(sec, nsec)
	}
	return s
}

func ipnet(p netip.Prefix) net.IPNet {
	return net.IPNet{IP: p.Addr().AsSlice(), Mask: net.CIDRMask(p.Bits(), p.Addr().BitLen())}
}

func ips(a []netip.Addr) []net.IP {
	out := make([]net.IP, 0, len(a))
	for _, x := range a {
		out = append(out, x.AsSlice())
	}
	return out
}

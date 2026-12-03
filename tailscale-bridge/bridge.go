package tsbridge

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"strings"
	"sync"

	"tailscale.com/ipn"
	"tailscale.com/net/netmon"
	"tailscale.com/tsnet"
)

// StatusCallback is implemented on the Android/Kotlin side to receive live Tailscale state updates
// and provide network interfaces via ConnectivityManager (bypassing Android 11+ netlink SELinux restrictions).
type StatusCallback interface {
	OnStateChanged(state string, ip string, loginURL string, detail string)
	OnLog(line string)
	GetInterfacesJson() string
}

type androidIfaceDTO struct {
	Name      string   `json:"name"`
	Index     int      `json:"index"`
	MTU       int      `json:"mtu"`
	Up        bool     `json:"up"`
	Loopback  bool     `json:"loopback"`
	IsDefault bool     `json:"isDefault"`
	Addrs     []string `json:"addrs"`
}

func registerAndroidInterfaceGetter() {
	netmon.RegisterInterfaceGetter(func() ([]netmon.Interface, error) {
		mu.Lock()
		cb := callback
		mu.Unlock()

		var dtos []androidIfaceDTO
		if cb != nil {
			raw := strings.TrimSpace(cb.GetInterfacesJson())
			if raw != "" {
				_ = json.Unmarshal([]byte(raw), &dtos)
			}
		}

		var out []netmon.Interface
		for i, d := range dtos {
			name := strings.TrimSpace(d.Name)
			if name == "" {
				continue
			}
			idx := d.Index
			if idx <= 0 {
				idx = i + 1
			}
			mtu := d.MTU
			if mtu <= 0 {
				mtu = 1500
			}
			flags := net.FlagMulticast | net.FlagBroadcast
			if d.Up {
				flags |= net.FlagUp
			}
			if d.Loopback {
				flags |= net.FlagLoopback
			}
			var addrs []net.Addr
			for _, cidr := range d.Addrs {
				ip, ipNet, err := net.ParseCIDR(strings.TrimSpace(cidr))
				if err != nil {
					if parsed := net.ParseIP(strings.TrimSpace(cidr)); parsed != nil {
						bits := 32
						if parsed.To4() == nil {
							bits = 128
						}
						addrs = append(addrs, &net.IPNet{IP: parsed, Mask: net.CIDRMask(bits, bits)})
					}
					continue
				}
				addrs = append(addrs, &net.IPNet{IP: ip, Mask: ipNet.Mask})
			}
			if d.IsDefault {
				setAndroidDefaultRouteInterface(name)
			}
			out = append(out, netmon.Interface{
				Interface: &net.Interface{
					Index: idx,
					MTU:   mtu,
					Name:  name,
					Flags: flags,
				},
				AltAddrs: addrs,
			})
		}

		// Always ensure loopback exists so netmon never sees a completely empty interface table
		hasLoopback := false
		for _, iface := range out {
			if iface.IsLoopback() {
				hasLoopback = true
				break
			}
		}
		if !hasLoopback {
			out = append(out, netmon.Interface{
				Interface: &net.Interface{
					Index: len(out) + 1,
					MTU:   65536,
					Name:  "lo",
					Flags: net.FlagUp | net.FlagLoopback,
				},
				AltAddrs: []net.Addr{
					&net.IPNet{IP: net.IPv4(127, 0, 0, 1), Mask: net.CIDRMask(8, 32)},
				},
			})
		}

		return out, nil
	})
}

var (
	mu          sync.Mutex
	server      *tsnet.Server
	runCancel   context.CancelFunc
	callback    StatusCallback
	curState    = "STOPPED"
	curIP       = ""
	curLoginURL = ""
	curDetail   = ""
	relays      = make(map[string]*sipRelayInstance)
)

// Start boots an embedded userspace Tailscale node (tsnet) without touching Android's VpnService.
// authKey and controlURL are optional (leave controlURL empty for official Tailscale, or pass Headscale URL).
func Start(stateDir, hostname, authKey, controlURL string, cb StatusCallback) error {
	mu.Lock()
	if server != nil {
		callback = cb
		mu.Unlock()
		emitState()
		return nil
	}
	callback = cb
	curState = "STARTING"
	curIP = ""
	curLoginURL = ""
	curDetail = ""

	h := strings.TrimSpace(hostname)
	if h == "" {
		h = "novadialer"
	}

	srv := &tsnet.Server{
		Hostname:   h,
		Dir:        stateDir,
		AuthKey:    strings.TrimSpace(authKey),
		ControlURL: strings.TrimSpace(controlURL),
		Logf: func(format string, args ...any) {
			// Keep noisy internal tsnet logs quiet unless error-relevant
		},
	}

	ctx, cancel := context.WithCancel(context.Background())
	server = srv
	runCancel = cancel
	mu.Unlock()

	emitState()
	emitLog("Starting embedded userspace Tailscale (tsnet)...")

	registerAndroidInterfaceGetter()
	go runServerLoop(ctx, srv)
	return nil
}

func runServerLoop(ctx context.Context, srv *tsnet.Server) {
	if err := srv.Start(); err != nil {
		setState("ERROR", "", "", err.Error())
		emitLog("tsnet start error: " + err.Error())
		return
	}

	lc, err := srv.LocalClient()
	if err != nil {
		setState("ERROR", "", "", err.Error())
		emitLog("tsnet LocalClient error: " + err.Error())
		return
	}

	// Watch Tailscale IPN bus for interactive BrowseToURL login & Running IPv4 state
	watcher, err := lc.WatchIPNBus(ctx, ipn.NotifyInitialState)
	if err != nil {
		setState("ERROR", "", "", err.Error())
		emitLog("tsnet WatchIPNBus error: " + err.Error())
		return
	}
	defer watcher.Close()

	for {
		n, err := watcher.Next()
		if err != nil {
			if ctx.Err() != nil {
				return
			}
			setState("ERROR", "", "", err.Error())
			emitLog("tsnet bus error: " + err.Error())
			return
		}

		if n.BrowseToURL != nil && *n.BrowseToURL != "" {
			url := *n.BrowseToURL
			setState("NEEDS_LOGIN", "", url, "Sign in to Tailscale in browser")
			emitLog("Tailscale login required")
		}

		if n.State != nil {
			switch *n.State {
			case ipn.NeedsLogin:
				mu.Lock()
				loginURL := curLoginURL
				mu.Unlock()
				setState("NEEDS_LOGIN", "", loginURL, "Sign in required")
			case ipn.Starting:
				setState("STARTING", "", "", "Connecting to Tailnet...")
			case ipn.Running:
				ip := fetchTailscaleIPv4(ctx, srv)
				setState("RUNNING", ip, "", "Connected (userspace, no VPN slot)")
				emitLog("Tailscale userspace connected: " + ip)
			case ipn.Stopped:
				setState("STOPPED", "", "", "")
			}
		}
	}
}

func fetchTailscaleIPv4(ctx context.Context, srv *tsnet.Server) string {
	lc, err := srv.LocalClient()
	if err != nil {
		return ""
	}
	st, err := lc.Status(ctx)
	if err != nil || st == nil {
		return ""
	}
	for _, addr := range st.TailscaleIPs {
		if addr.Is4() {
			return addr.String()
		}
	}
	return ""
}

// Stop shuts down all SIP/RTP relays and stops the embedded tsnet node.
func Stop() {
	mu.Lock()
	cancel := runCancel
	srv := server
	runCancel = nil
	server = nil
	for k, r := range relays {
		r.close()
		delete(relays, k)
	}
	curState = "STOPPED"
	curIP = ""
	curLoginURL = ""
	curDetail = ""
	mu.Unlock()

	if cancel != nil {
		cancel()
	}
	if srv != nil {
		_ = srv.Close()
	}
	emitState()
	emitLog("Embedded Tailscale stopped")
}

// Logout logs out the current Tailscale node and stops tsnet.
func Logout() {
	mu.Lock()
	srv := server
	mu.Unlock()

	if srv != nil {
		if lc, err := srv.LocalClient(); err == nil {
			_ = lc.Logout(context.Background())
		}
	}
	Stop()
}

// EnsureSipRelay opens (or reuses) a local loopback SIP+RTP relay on 127.0.0.1:<port>
// forwarding traffic to remoteHost:remotePort inside the embedded Tailnet.
// Returns the local port (> 0), or -1 if Tailscale is not running or relay creation fails.
func EnsureSipRelay(remoteHost string, remotePort int, transport string) int {
	mu.Lock()
	srv := server
	state := curState
	mu.Unlock()

	if srv == nil || state != "RUNNING" {
		return -1
	}

	t := strings.ToUpper(strings.TrimSpace(transport))
	if t != "TCP" {
		t = "UDP"
	}
	key := fmt.Sprintf("%s:%d:%s", strings.ToLower(strings.TrimSpace(remoteHost)), remotePort, t)

	mu.Lock()
	if existing, ok := relays[key]; ok {
		port := existing.localPort
		mu.Unlock()
		return port
	}
	mu.Unlock()

	inst, err := startSipRelay(context.Background(), srv, GetTailscaleIP, strings.TrimSpace(remoteHost), remotePort, t)
	if err != nil {
		emitLog("SIP relay error for " + key + ": " + err.Error())
		return -1
	}

	mu.Lock()
	if server == nil {
		mu.Unlock()
		inst.close()
		return -1
	}
	relays[key] = inst
	port := inst.localPort
	mu.Unlock()

	emitLog(fmt.Sprintf("Tailnet SIP relay ready: 127.0.0.1:%d -> %s (%s)", port, remoteHost, t))
	return port
}

// StopAllRelays closes all active loopback SIP/RTP relays without stopping tsnet.
func StopAllRelays() {
	mu.Lock()
	for k, r := range relays {
		r.close()
		delete(relays, k)
	}
	mu.Unlock()
}

func GetState() string {
	mu.Lock()
	defer mu.Unlock()
	return curState
}

func GetTailscaleIP() string {
	mu.Lock()
	defer mu.Unlock()
	return curIP
}

func GetLoginURL() string {
	mu.Lock()
	defer mu.Unlock()
	return curLoginURL
}

func setState(state, ip, loginURL, detail string) {
	mu.Lock()
	curState = state
	if ip != "" || state != "RUNNING" {
		curIP = ip
	}
	curLoginURL = loginURL
	curDetail = detail
	cb := callback
	mu.Unlock()

	if cb != nil {
		cb.OnStateChanged(state, ip, loginURL, detail)
	}
}

func emitState() {
	mu.Lock()
	state, ip, url, detail, cb := curState, curIP, curLoginURL, curDetail, callback
	mu.Unlock()
	if cb != nil {
		cb.OnStateChanged(state, ip, url, detail)
	}
}

func emitLog(line string) {
	mu.Lock()
	cb := callback
	mu.Unlock()
	if cb != nil {
		cb.OnLog(line)
	}
}

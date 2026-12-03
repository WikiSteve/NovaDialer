package tsbridge

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"strings"
	"sync"
	"time"

	"tailscale.com/tsnet"
)

// rtpRelay bridges bidirectional UDP RTP audio between local liblinphone (127.0.0.1)
// and a remote PBX inside Tailscale's userspace network (tsnet).
type rtpRelay struct {
	mu           sync.Mutex
	localConn    *net.UDPConn
	tailConn     net.PacketConn
	localPort    int
	tailPort     int
	localTarget  *net.UDPAddr
	remoteTarget net.Addr
	lastActive   time.Time
	closed       bool
}

func newRtpRelay(srv *tsnet.Server) (*rtpRelay, error) {
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		return nil, fmt.Errorf("listen local rtp: %w", err)
	}
	tailConn, err := srv.ListenPacket("udp4", ":0")
	if err != nil {
		_ = localConn.Close()
		return nil, fmt.Errorf("listen tailnet rtp: %w", err)
	}

	localPort := localConn.LocalAddr().(*net.UDPAddr).Port
	_, tailPortStr, err := net.SplitHostPort(tailConn.LocalAddr().String())
	if err != nil {
		_ = localConn.Close()
		_ = tailConn.Close()
		return nil, fmt.Errorf("parse tailnet rtp port: %w", err)
	}
	tailPort, _ := strconv.Atoi(tailPortStr)

	r := &rtpRelay{
		localConn:  localConn,
		tailConn:   tailConn,
		localPort:  localPort,
		tailPort:   tailPort,
		lastActive: time.Now(),
	}

	go r.pumpLocalToTailnet()
	go r.pumpTailnetToLocal()
	return r, nil
}

func (r *rtpRelay) setLocalTarget(port int) {
	r.mu.Lock()
	r.localTarget = &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: port}
	r.lastActive = time.Now()
	r.mu.Unlock()
}

func (r *rtpRelay) setRemoteTarget(ip string, port int) {
	parsed := net.ParseIP(ip)
	if parsed == nil || port <= 0 {
		return
	}
	r.mu.Lock()
	r.remoteTarget = &net.UDPAddr{IP: parsed, Port: port}
	r.lastActive = time.Now()
	r.mu.Unlock()
}

func (r *rtpRelay) pumpLocalToTailnet() {
	defer func() { _ = recover() }()
	buf := make([]byte, 4096)
	for {
		n, src, err := r.localConn.ReadFromUDP(buf)
		if err != nil {
			return
		}
		r.mu.Lock()
		r.localTarget = src
		dst := r.remoteTarget
		r.lastActive = time.Now()
		r.mu.Unlock()
		if dst != nil && n > 0 {
			_, _ = r.tailConn.WriteTo(buf[:n], dst)
		}
	}
}

func (r *rtpRelay) pumpTailnetToLocal() {
	defer func() { _ = recover() }()
	buf := make([]byte, 4096)
	for {
		n, src, err := r.tailConn.ReadFrom(buf)
		if err != nil {
			return
		}
		r.mu.Lock()
		if r.remoteTarget == nil {
			r.remoteTarget = src
		}
		dst := r.localTarget
		r.lastActive = time.Now()
		r.mu.Unlock()
		if dst != nil && n > 0 {
			_, _ = r.localConn.WriteToUDP(buf[:n], dst)
		}
	}
}

func (r *rtpRelay) isIdle(maxIdle time.Duration) bool {
	r.mu.Lock()
	defer r.mu.Unlock()
	return time.Since(r.lastActive) > maxIdle
}

func (r *rtpRelay) close() {
	r.mu.Lock()
	if r.closed {
		r.mu.Unlock()
		return
	}
	r.closed = true
	r.mu.Unlock()
	_ = r.localConn.Close()
	_ = r.tailConn.Close()
}

// sipRelayInstance manages a loopback SIP relay (UDP or TCP) plus dynamic RTP relays.
type sipRelayInstance struct {
	key        string
	transport  string
	remoteHost string
	remotePort int
	localPort  int

	srv    *tsnet.Server
	getIP  func() string
	cancel context.CancelFunc

	mu         sync.Mutex
	udpLocal   *net.UDPConn
	udpTail    net.PacketConn
	tcpListen  net.Listener
	lastClient *net.UDPAddr
	rtpRelays  []*rtpRelay
}

func startSipRelay(
	parentCtx context.Context,
	srv *tsnet.Server,
	getIP func() string,
	remoteHost string,
	remotePort int,
	transport string,
) (*sipRelayInstance, error) {
	ctx, cancel := context.WithCancel(parentCtx)
	t := strings.ToUpper(strings.TrimSpace(transport))
	if t != "TCP" {
		t = "UDP"
	}

	inst := &sipRelayInstance{
		key:        fmt.Sprintf("%s:%d:%s", strings.ToLower(remoteHost), remotePort, t),
		transport:  t,
		remoteHost: remoteHost,
		remotePort: remotePort,
		srv:        srv,
		getIP:      getIP,
		cancel:     cancel,
	}

	if t == "UDP" {
		if err := inst.startUdp(ctx); err != nil {
			cancel()
			return nil, err
		}
	} else {
		if err := inst.startTcp(ctx); err != nil {
			cancel()
			return nil, err
		}
	}

	go inst.cleanupLoop(ctx)
	return inst, nil
}

func (s *sipRelayInstance) startUdp(ctx context.Context) error {
	localConn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 0})
	if err != nil {
		return fmt.Errorf("listen local sip udp: %w", err)
	}
	tailConn, err := s.srv.ListenPacket("udp4", ":0")
	if err != nil {
		_ = localConn.Close()
		return fmt.Errorf("listen tailnet sip udp: %w", err)
	}

	s.udpLocal = localConn
	s.udpTail = tailConn
	s.localPort = localConn.LocalAddr().(*net.UDPAddr).Port

	_, tailPortStr, _ := net.SplitHostPort(tailConn.LocalAddr().String())
	localProxyAddr := fmt.Sprintf("127.0.0.1:%d", s.localPort)

	// Local liblinphone -> Tailnet PBX
	go func() {
		defer func() { _ = recover() }()
		buf := make([]byte, 65535)
		for {
			n, src, err := localConn.ReadFromUDP(buf)
			if err != nil {
				return
			}
			s.mu.Lock()
			s.lastClient = src
			s.mu.Unlock()

			remoteAddr, err := s.resolveRemoteUdp(ctx)
			if err != nil {
				continue
			}

			tailIP := s.getIP()
			tailAddr := ""
			if tailIP != "" && tailPortStr != "" {
				tailAddr = net.JoinHostPort(tailIP, tailPortStr)
			}

			outPacket := s.processOutboundSip(buf[:n], src.String(), localProxyAddr, tailAddr, tailIP)
			_, _ = tailConn.WriteTo(outPacket, remoteAddr)
		}
	}()

	// Tailnet PBX -> Local liblinphone
	go func() {
		defer func() { _ = recover() }()
		buf := make([]byte, 65535)
		for {
			n, _, err := tailConn.ReadFrom(buf)
			if err != nil {
				return
			}
			s.mu.Lock()
			client := s.lastClient
			s.mu.Unlock()
			if client == nil {
				continue
			}
			inPacket := s.processInboundSip(buf[:n])
			_, _ = localConn.WriteToUDP(inPacket, client)
		}
	}()

	go func() {
		<-ctx.Done()
		_ = localConn.Close()
		_ = tailConn.Close()
	}()

	return nil
}

func (s *sipRelayInstance) startTcp(ctx context.Context) error {
	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		return fmt.Errorf("listen local sip tcp: %w", err)
	}
	s.tcpListen = ln
	s.localPort = ln.Addr().(*net.TCPAddr).Port
	localProxyAddr := fmt.Sprintf("127.0.0.1:%d", s.localPort)

	go func() {
		for {
			clientConn, err := ln.Accept()
			if err != nil {
				return
			}
			go s.handleTcpConnection(ctx, clientConn, localProxyAddr)
		}
	}()

	go func() {
		<-ctx.Done()
		_ = ln.Close()
	}()
	return nil
}

func (s *sipRelayInstance) handleTcpConnection(ctx context.Context, clientConn net.Conn, localProxyAddr string) {
	defer func() { _ = recover() }()
	defer clientConn.Close()
	remoteTarget := net.JoinHostPort(s.remoteHost, strconv.Itoa(s.remotePort))
	dialCtx, dialCancel := context.WithTimeout(ctx, 12*time.Second)
	remoteConn, err := s.srv.Dial(dialCtx, "tcp", remoteTarget)
	dialCancel()
	if err != nil {
		return
	}
	defer remoteConn.Close()

	var wg sync.WaitGroup
	wg.Add(2)

	// Outbound TCP SIP frames
	go func() {
		defer wg.Done()
		reader := bufio.NewReader(clientConn)
		tailIP := s.getIP()
		tailAddr := remoteConn.LocalAddr().String()
		for {
			frame, err := readSipTcpFrame(reader)
			if err != nil {
				return
			}
			rewritten := s.processOutboundSip(frame, clientConn.RemoteAddr().String(), localProxyAddr, tailAddr, tailIP)
			if _, err := remoteConn.Write(rewritten); err != nil {
				return
			}
		}
	}()

	// Inbound TCP SIP frames
	go func() {
		defer wg.Done()
		reader := bufio.NewReader(remoteConn)
		for {
			frame, err := readSipTcpFrame(reader)
			if err != nil {
				return
			}
			rewritten := s.processInboundSip(frame)
			if _, err := clientConn.Write(rewritten); err != nil {
				return
			}
		}
	}()

	wg.Wait()
}

func readSipTcpFrame(r *bufio.Reader) ([]byte, error) {
	var headerBuf strings.Builder
	for {
		line, err := r.ReadString('\n')
		if err != nil {
			return nil, err
		}
		// Keepalive CRLF ping
		if headerBuf.Len() == 0 && (line == "\r\n" || line == "\n") {
			return []byte(line), nil
		}
		headerBuf.WriteString(line)
		if line == "\r\n" || line == "\n" {
			break
		}
	}
	headers := headerBuf.String()
	contentLen := parseContentLength(headers)
	if contentLen <= 0 {
		return []byte(headers), nil
	}
	if contentLen > 256*1024 {
		return nil, errors.New("sip tcp body too large")
	}
	body := make([]byte, contentLen)
	if _, err := io.ReadFull(r, body); err != nil {
		return nil, err
	}
	out := make([]byte, 0, len(headers)+len(body))
	out = append(out, headers...)
	out = append(out, body...)
	return out, nil
}

func (s *sipRelayInstance) processOutboundSip(raw []byte, localClientAddr, localProxyAddr, tailAddr, tailIP string) []byte {
	headers, body, sep := splitSipMessage(raw)
	if sep == "" {
		return raw
	}
	newHeaders := rewriteSipHeadersForOutbound(headers, localClientAddr, localProxyAddr, tailAddr)
	newBody := body

	if isSdpMessage(newHeaders) && len(body) > 0 && tailIP != "" {
		if _, localRtpPort, ok := extractSdpAudioEndpoint(body); ok {
			relay := s.getOrCreateActiveRtpRelay()
			if relay != nil {
				relay.setLocalTarget(localRtpPort)
				newBody = rewriteSdpAudioEndpoint(body, tailIP, relay.tailPort)
				newHeaders = updateContentLength(newHeaders, len(newBody))
			}
		}
	}

	out := make([]byte, 0, len(newHeaders)+len(sep)+len(newBody))
	out = append(out, newHeaders...)
	out = append(out, sep...)
	out = append(out, newBody...)
	return out
}

func (s *sipRelayInstance) processInboundSip(raw []byte) []byte {
	headers, body, sep := splitSipMessage(raw)
	if sep == "" {
		return raw
	}
	newHeaders := headers
	newBody := body

	if isSdpMessage(headers) && len(body) > 0 {
		if remoteIP, remoteRtpPort, ok := extractSdpAudioEndpoint(body); ok {
			relay := s.getOrCreateActiveRtpRelay()
			if relay != nil {
				relay.setRemoteTarget(remoteIP, remoteRtpPort)
				newBody = rewriteSdpAudioEndpoint(body, "127.0.0.1", relay.localPort)
				newHeaders = updateContentLength(headers, len(newBody))
			}
		}
	}

	out := make([]byte, 0, len(newHeaders)+len(sep)+len(newBody))
	out = append(out, newHeaders...)
	out = append(out, sep...)
	out = append(out, newBody...)
	return out
}

func (s *sipRelayInstance) getOrCreateActiveRtpRelay() *rtpRelay {
	s.mu.Lock()
	defer s.mu.Unlock()

	// Reuse latest active RTP relay if recent (handles INVITE + 200 OK pair cleanly)
	if len(s.rtpRelays) > 0 {
		last := s.rtpRelays[len(s.rtpRelays)-1]
		if !last.isIdle(90 * time.Second) {
			return last
		}
	}
	r, err := newRtpRelay(s.srv)
	if err != nil {
		return nil
	}
	s.rtpRelays = append(s.rtpRelays, r)
	return r
}

func (s *sipRelayInstance) resolveRemoteUdp(ctx context.Context) (*net.UDPAddr, error) {
	if ip := net.ParseIP(s.remoteHost); ip != nil {
		return &net.UDPAddr{IP: ip, Port: s.remotePort}, nil
	}
	// Resolve MagicDNS (*.ts.net) via tsnet's own resolver
	lc, err := s.srv.LocalClient()
	if err == nil {
		if status, err := lc.Status(ctx); err == nil && status != nil {
			needle := strings.ToLower(strings.TrimSuffix(s.remoteHost, "."))
			for _, peer := range status.Peer {
				dnsName := strings.ToLower(strings.TrimSuffix(peer.DNSName, "."))
				hostName := strings.ToLower(peer.HostName)
				if dnsName == needle || hostName == needle {
					for _, addr := range peer.TailscaleIPs {
						if addr.Is4() {
							return &net.UDPAddr{IP: addr.AsSlice(), Port: s.remotePort}, nil
						}
					}
				}
			}
		}
	}
	ips, err := net.DefaultResolver.LookupIP(ctx, "ip4", s.remoteHost)
	if err != nil || len(ips) == 0 {
		return nil, fmt.Errorf("cannot resolve %s", s.remoteHost)
	}
	return &net.UDPAddr{IP: ips[0], Port: s.remotePort}, nil
}

func (s *sipRelayInstance) cleanupLoop(ctx context.Context) {
	ticker := time.NewTicker(2 * time.Minute)
	defer ticker.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			s.mu.Lock()
			kept := s.rtpRelays[:0]
			for _, r := range s.rtpRelays {
				if r.isIdle(10 * time.Minute) {
					r.close()
				} else {
					kept = append(kept, r)
				}
			}
			s.rtpRelays = kept
			s.mu.Unlock()
		}
	}
}

func (s *sipRelayInstance) close() {
	s.cancel()
	s.mu.Lock()
	for _, r := range s.rtpRelays {
		r.close()
	}
	s.rtpRelays = nil
	s.mu.Unlock()
}

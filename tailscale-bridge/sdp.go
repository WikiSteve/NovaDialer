package tsbridge

import (
	"bytes"
	"fmt"
	"strconv"
	"strings"
)

// sdpMediaEndpoint holds parsed IPv4 connection info and ports for a single SDP media section.
type sdpMediaEndpoint struct {
	IP       string
	Port     int
	RtcpPort int
	RtcpMux  bool
}

// sdpEndpoints holds parsed audio and video endpoints from an SDP payload.
type sdpEndpoints struct {
	SessionIP string
	Audio     *sdpMediaEndpoint
	Video     *sdpMediaEndpoint
}

// sdpMediaRewrite describes target ports for rewriting one SDP media section.
type sdpMediaRewrite struct {
	Port     int
	RtcpPort int
}

// sdpRewriteSpec describes target IP and optional audio/video port rewrites.
type sdpRewriteSpec struct {
	IP    string
	Audio *sdpMediaRewrite
	Video *sdpMediaRewrite
}

// splitSipMessage splits a raw SIP datagram/frame into header text, body bytes, and separator.
func splitSipMessage(raw []byte) (string, []byte, string) {
	if idx := bytes.Index(raw, []byte("\r\n\r\n")); idx >= 0 {
		return string(raw[:idx]), raw[idx+4:], "\r\n\r\n"
	}
	if idx := bytes.Index(raw, []byte("\n\n")); idx >= 0 {
		return string(raw[:idx]), raw[idx+2:], "\n\n"
	}
	return string(raw), nil, ""
}

// isSdpMessage returns true if the SIP headers indicate an application/sdp body.
func isSdpMessage(headers string) bool {
	lower := strings.ToLower(headers)
	return strings.Contains(lower, "application/sdp")
}

// extractSdpEndpoints parses session-level and media-level IPv4 connection addresses,
// RTP ports, explicit a=rtcp ports, and a=rtcp-mux flags for both audio and video sections.
func extractSdpEndpoints(sdp []byte) sdpEndpoints {
	var res sdpEndpoints
	if len(sdp) == 0 {
		return res
	}
	lines := strings.Split(strings.ReplaceAll(string(sdp), "\r\n", "\n"), "\n")
	var current *sdpMediaEndpoint

	for _, rawLine := range lines {
		line := strings.TrimSpace(rawLine)
		switch {
		case strings.HasPrefix(line, "m="):
			current = nil
			fields := strings.Fields(line)
			if len(fields) >= 2 {
				port, err := strconv.Atoi(fields[1])
				if err != nil || port < 0 || port > 65535 {
					port = 0
				}
				switch fields[0] {
				case "m=audio":
					if res.Audio == nil {
						res.Audio = &sdpMediaEndpoint{Port: port}
					}
					current = res.Audio
				case "m=video":
					if res.Video == nil {
						res.Video = &sdpMediaEndpoint{Port: port}
					}
					current = res.Video
				}
			}
		case strings.HasPrefix(line, "c=IN IP4 "):
			fields := strings.Fields(line)
			if len(fields) >= 3 {
				ip := strings.Split(fields[2], "/")[0]
				if current != nil {
					current.IP = ip
				} else if res.SessionIP == "" {
					res.SessionIP = ip
				}
			}
		case strings.HasPrefix(line, "a=rtcp:"):
			if current != nil {
				rest := strings.TrimPrefix(line, "a=rtcp:")
				fields := strings.Fields(rest)
				if len(fields) >= 1 {
					if p, err := strconv.Atoi(fields[0]); err == nil && p > 0 && p <= 65535 {
						current.RtcpPort = p
					}
				}
			}
		case line == "a=rtcp-mux":
			if current != nil {
				current.RtcpMux = true
			}
		}
	}

	if res.Audio != nil && res.Audio.IP == "" {
		res.Audio.IP = res.SessionIP
	}
	if res.Video != nil && res.Video.IP == "" {
		res.Video.IP = res.SessionIP
	}
	return res
}

// extractSdpAudioEndpoint extracts the IPv4 connection address (c=IN IP4 ...)
// and audio media port (m=audio <port> ...) from an SDP payload.
func extractSdpAudioEndpoint(sdp []byte) (string, int, bool) {
	ep := extractSdpEndpoints(sdp)
	if ep.Audio == nil || ep.Audio.IP == "" || ep.Audio.Port <= 0 {
		return "", 0, false
	}
	return ep.Audio.IP, ep.Audio.Port, true
}

// rewriteSdpEndpoints rewrites IPv4 origin/connection lines and active audio/video RTP/RTCP ports
// while preserving all security attributes (a=crypto, a=fingerprint, a=zrtp-hash, etc.).
func rewriteSdpEndpoints(sdp []byte, spec sdpRewriteSpec) []byte {
	if len(sdp) == 0 || spec.IP == "" {
		return sdp
	}
	lineEnding := "\r\n"
	if !bytes.Contains(sdp, []byte("\r\n")) {
		lineEnding = "\n"
	}
	normalized := strings.ReplaceAll(string(sdp), "\r\n", "\n")
	lines := strings.Split(normalized, "\n")

	// Pre-scan which media sections already contain a=rtcp: or a=rtcp-mux
	hasRtcpLine := map[string]bool{}
	hasRtcpMux := map[string]bool{}
	scanSection := ""
	for _, rawLine := range lines {
		line := strings.TrimSpace(rawLine)
		if strings.HasPrefix(line, "m=") {
			fields := strings.Fields(line)
			if len(fields) >= 1 {
				scanSection = strings.TrimPrefix(fields[0], "m=")
			}
		} else if strings.HasPrefix(line, "a=rtcp:") && scanSection != "" {
			hasRtcpLine[scanSection] = true
		} else if line == "a=rtcp-mux" && scanSection != "" {
			hasRtcpMux[scanSection] = true
		}
	}

	out := make([]string, 0, len(lines)+2)
	section := ""

	rewriteMedia := func(line string, rw *sdpMediaRewrite, mediaName string) {
		fields := strings.Fields(line)
		if len(fields) >= 2 {
			origPort, err := strconv.Atoi(fields[1])
			if err == nil && origPort > 0 && rw != nil && rw.Port > 0 {
				fields[1] = strconv.Itoa(rw.Port)
				out = append(out, strings.Join(fields, " "))
				// Inject explicit a=rtcp:<port> when OS assigned a non-adjacent RTCP port
				if rw.RtcpPort > 0 && !hasRtcpLine[mediaName] && !hasRtcpMux[mediaName] {
					out = append(out, fmt.Sprintf("a=rtcp:%d IN IP4 %s", rw.RtcpPort, spec.IP))
				}
				return
			}
		}
		out = append(out, line)
	}

	for _, line := range lines {
		trimmed := strings.TrimSpace(line)
		switch {
		case strings.HasPrefix(trimmed, "m=audio "):
			section = "audio"
			rewriteMedia(line, spec.Audio, "audio")
		case strings.HasPrefix(trimmed, "m=video "):
			section = "video"
			rewriteMedia(line, spec.Video, "video")
		case strings.HasPrefix(trimmed, "m="):
			fields := strings.Fields(trimmed)
			if len(fields) >= 1 {
				section = strings.TrimPrefix(fields[0], "m=")
			} else {
				section = "other"
			}
			out = append(out, line)
		case strings.HasPrefix(trimmed, "c=IN IP4 "):
			out = append(out, "c=IN IP4 "+spec.IP)
		case strings.HasPrefix(trimmed, "o="):
			// o=<username> <sess-id> <sess-version> IN IP4 <unicast-address>
			fields := strings.Fields(line)
			if len(fields) >= 6 && fields[3] == "IN" && fields[4] == "IP4" {
				fields[5] = spec.IP
				out = append(out, strings.Join(fields, " "))
			} else {
				out = append(out, line)
			}
		case strings.HasPrefix(trimmed, "a=rtcp:"):
			var rw *sdpMediaRewrite
			if section == "audio" {
				rw = spec.Audio
			} else if section == "video" {
				rw = spec.Video
			}
			if rw != nil && rw.RtcpPort > 0 {
				rest := strings.TrimPrefix(trimmed, "a=rtcp:")
				fields := strings.Fields(rest)
				if len(fields) >= 4 && fields[1] == "IN" && fields[2] == "IP4" {
					out = append(out, fmt.Sprintf("a=rtcp:%d IN IP4 %s", rw.RtcpPort, spec.IP))
				} else {
					out = append(out, fmt.Sprintf("a=rtcp:%d", rw.RtcpPort))
				}
			} else {
				out = append(out, line)
			}
		default:
			out = append(out, line)
		}
	}
	return []byte(strings.Join(out, lineEnding))
}

// rewriteSdpAudioEndpoint replaces c=IN IP4, o=... IN IP4, and m=audio <port> with newIP and newPort.
func rewriteSdpAudioEndpoint(sdp []byte, newIP string, newPort int) []byte {
	if len(sdp) == 0 || newIP == "" || newPort <= 0 {
		return sdp
	}
	return rewriteSdpEndpoints(sdp, sdpRewriteSpec{
		IP:    newIP,
		Audio: &sdpMediaRewrite{Port: newPort},
	})
}

// rewriteSipHeadersForOutbound rewrites loopback addresses in Via/Contact headers
// so the remote Tailnet PBX routes replies and incoming calls back to our Tailscale IP.
func rewriteSipHeadersForOutbound(headers, localClientAddr, localProxyAddr, tailnetAddr string) string {
	if tailnetAddr == "" {
		return headers
	}
	res := headers
	if localClientAddr != "" {
		res = strings.ReplaceAll(res, localClientAddr, tailnetAddr)
	}
	if localProxyAddr != "" {
		res = strings.ReplaceAll(res, localProxyAddr, tailnetAddr)
	}
	return res
}

// updateContentLength sets the Content-Length (or compact l:) SIP header to exact bodyLen.
func updateContentLength(headers string, bodyLen int) string {
	lineEnding := "\r\n"
	if !strings.Contains(headers, "\r\n") {
		lineEnding = "\n"
	}
	lines := strings.Split(strings.ReplaceAll(headers, "\r\n", "\n"), "\n")
	updated := false
	for i, line := range lines {
		lower := strings.ToLower(strings.TrimSpace(line))
		if strings.HasPrefix(lower, "content-length:") {
			lines[i] = fmt.Sprintf("Content-Length: %d", bodyLen)
			updated = true
		} else if strings.HasPrefix(lower, "l:") {
			lines[i] = fmt.Sprintf("l: %d", bodyLen)
			updated = true
		}
	}
	if !updated && bodyLen > 0 {
		lines = append(lines, fmt.Sprintf("Content-Length: %d", bodyLen))
	}
	return strings.Join(lines, lineEnding)
}

// parseContentLength extracts the Content-Length value from SIP headers (0 if absent).
func parseContentLength(headers string) int {
	lines := strings.Split(strings.ReplaceAll(headers, "\r\n", "\n"), "\n")
	for _, line := range lines {
		trimmed := strings.TrimSpace(line)
		lower := strings.ToLower(trimmed)
		if strings.HasPrefix(lower, "content-length:") {
			val := strings.TrimSpace(trimmed[len("content-length:"):])
			if n, err := strconv.Atoi(val); err == nil && n >= 0 {
				return n
			}
		} else if strings.HasPrefix(lower, "l:") {
			val := strings.TrimSpace(trimmed[len("l:"):])
			if n, err := strconv.Atoi(val); err == nil && n >= 0 {
				return n
			}
		}
	}
	return 0
}

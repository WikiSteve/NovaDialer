package tsbridge

import (
	"bytes"
	"fmt"
	"strconv"
	"strings"
)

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

// extractSdpAudioEndpoint extracts the IPv4 connection address (c=IN IP4 ...)
// and audio media port (m=audio <port> ...) from an SDP payload.
func extractSdpAudioEndpoint(sdp []byte) (string, int, bool) {
	if len(sdp) == 0 {
		return "", 0, false
	}
	lines := strings.Split(strings.ReplaceAll(string(sdp), "\r\n", "\n"), "\n")
	var ip string
	var port int
	for _, line := range lines {
		line = strings.TrimSpace(line)
		if strings.HasPrefix(line, "c=IN IP4 ") {
			fields := strings.Fields(line)
			if len(fields) >= 3 {
				ip = strings.Split(fields[2], "/")[0]
			}
		} else if strings.HasPrefix(line, "m=audio ") {
			fields := strings.Fields(line)
			if len(fields) >= 2 {
				if p, err := strconv.Atoi(fields[1]); err == nil && p > 0 && p <= 65535 {
					port = p
				}
			}
		}
	}
	return ip, port, ip != "" && port > 0
}

// rewriteSdpAudioEndpoint replaces c=IN IP4, o=... IN IP4, and m=audio <port> with newIP and newPort.
func rewriteSdpAudioEndpoint(sdp []byte, newIP string, newPort int) []byte {
	if len(sdp) == 0 || newIP == "" || newPort <= 0 {
		return sdp
	}
	lineEnding := "\r\n"
	if !bytes.Contains(sdp, []byte("\r\n")) {
		lineEnding = "\n"
	}
	normalized := strings.ReplaceAll(string(sdp), "\r\n", "\n")
	lines := strings.Split(normalized, "\n")
	out := make([]string, 0, len(lines))

	for _, line := range lines {
		switch {
		case strings.HasPrefix(line, "c=IN IP4 "):
			out = append(out, "c=IN IP4 "+newIP)
		case strings.HasPrefix(line, "o="):
			// o=<username> <sess-id> <sess-version> IN IP4 <unicast-address>
			fields := strings.Fields(line)
			if len(fields) >= 6 && fields[3] == "IN" && fields[4] == "IP4" {
				fields[5] = newIP
				out = append(out, strings.Join(fields, " "))
			} else {
				out = append(out, line)
			}
		case strings.HasPrefix(line, "m=audio "):
			fields := strings.Fields(line)
			if len(fields) >= 2 {
				fields[1] = strconv.Itoa(newPort)
				out = append(out, strings.Join(fields, " "))
			} else {
				out = append(out, line)
			}
		default:
			out = append(out, line)
		}
	}
	return []byte(strings.Join(out, lineEnding))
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

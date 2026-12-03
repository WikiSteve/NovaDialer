package tsbridge

import (
	"strings"
	"testing"
)

func TestSdpExtractAndRewriteAudioEndpoint(t *testing.T) {
	sdp := strings.Join([]string{
		"v=0",
		"o=101 1234 5678 IN IP4 127.0.0.1",
		"s=Talk",
		"c=IN IP4 127.0.0.1",
		"t=0 0",
		"m=audio 7078 RTP/AVP 96 0 8",
		"a=rtpmap:96 opus/48000/2",
		"",
	}, "\r\n")

	ip, port, ok := extractSdpAudioEndpoint([]byte(sdp))
	if !ok || ip != "127.0.0.1" || port != 7078 {
		t.Fatalf("unexpected extract result: ip=%q port=%d ok=%v", ip, port, ok)
	}

	rewritten := string(rewriteSdpAudioEndpoint([]byte(sdp), "100.88.12.34", 41234))
	if !strings.Contains(rewritten, "c=IN IP4 100.88.12.34\r\n") {
		t.Fatalf("c= line not rewritten:\n%s", rewritten)
	}
	if !strings.Contains(rewritten, "o=101 1234 5678 IN IP4 100.88.12.34\r\n") {
		t.Fatalf("o= line not rewritten:\n%s", rewritten)
	}
	if !strings.Contains(rewritten, "m=audio 41234 RTP/AVP 96 0 8\r\n") {
		t.Fatalf("m=audio line not rewritten:\n%s", rewritten)
	}
}

func TestRewriteSipHeadersAndContentLength(t *testing.T) {
	raw := strings.Join([]string{
		"INVITE sip:200@pbx.ts.net SIP/2.0",
		"Via: SIP/2.0/UDP 127.0.0.1:50612;branch=z9hG4bK123",
		"Contact: <sip:101@127.0.0.1:50612>",
		"Content-Type: application/sdp",
		"Content-Length: 5",
		"",
		"v=0\r\nc=IN IP4 127.0.0.1\r\nm=audio 7078 RTP/AVP 0\r\n",
	}, "\r\n")

	headers, body, sep := splitSipMessage([]byte(raw))
	if sep != "\r\n\r\n" || !isSdpMessage(headers) {
		t.Fatalf("failed to split SDP SIP message")
	}

	newHeaders := rewriteSipHeadersForOutbound(headers, "127.0.0.1:50612", "127.0.0.1:55000", "100.88.12.34:45000")
	if strings.Contains(newHeaders, "127.0.0.1:50612") {
		t.Fatalf("loopback address leaked in headers:\n%s", newHeaders)
	}
	if !strings.Contains(newHeaders, "100.88.12.34:45000") {
		t.Fatalf("tailnet address missing in headers:\n%s", newHeaders)
	}

	newBody := rewriteSdpAudioEndpoint(body, "100.88.12.34", 49152)
	newHeaders = updateContentLength(newHeaders, len(newBody))
	if got := parseContentLength(newHeaders); got != len(newBody) {
		t.Fatalf("Content-Length mismatch: got %d want %d", got, len(newBody))
	}
}

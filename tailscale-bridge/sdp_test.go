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

func TestSdpAudioVideoWithRtcpAndEncryptionPreserved(t *testing.T) {
	sdp := strings.Join([]string{
		"v=0",
		"o=101 1234 5678 IN IP4 127.0.0.1",
		"s=VideoCall",
		"c=IN IP4 127.0.0.1",
		"t=0 0",
		"m=audio 7078 RTP/SAVP 96 0",
		"a=rtpmap:96 opus/48000/2",
		"a=crypto:1 AES_CM_128_HMAC_SHA1_80 inline:d0RmdmcmVCspeEc3QGZiNWpVLFJhQX1cfHAwJSoj",
		"a=zrtp-hash:1.10 abcdef1234567890",
		"m=video 9078 RTP/SAVP 98",
		"c=IN IP4 127.0.0.1",
		"a=rtpmap:98 VP8/90000",
		"a=rtcp:9079 IN IP4 127.0.0.1",
		"a=fingerprint:sha-256 AA:BB:CC:DD",
		"",
	}, "\r\n")

	ep := extractSdpEndpoints([]byte(sdp))
	if ep.Audio == nil || ep.Audio.Port != 7078 || ep.Audio.IP != "127.0.0.1" {
		t.Fatalf("unexpected audio endpoint: %+v", ep.Audio)
	}
	if ep.Video == nil || ep.Video.Port != 9078 || ep.Video.RtcpPort != 9079 || ep.Video.IP != "127.0.0.1" {
		t.Fatalf("unexpected video endpoint: %+v", ep.Video)
	}

	rewritten := string(rewriteSdpEndpoints([]byte(sdp), sdpRewriteSpec{
		IP:    "100.88.12.34",
		Audio: &sdpMediaRewrite{Port: 41000, RtcpPort: 41005},
		Video: &sdpMediaRewrite{Port: 42000, RtcpPort: 42009},
	}))

	checks := []string{
		"o=101 1234 5678 IN IP4 100.88.12.34\r\n",
		"c=IN IP4 100.88.12.34\r\n",
		"m=audio 41000 RTP/SAVP 96 0\r\n",
		"a=rtcp:41005 IN IP4 100.88.12.34\r\n",
		"m=video 42000 RTP/SAVP 98\r\n",
		"a=rtcp:42009 IN IP4 100.88.12.34\r\n",
		"a=crypto:1 AES_CM_128_HMAC_SHA1_80 inline:d0RmdmcmVCspeEc3QGZiNWpVLFJhQX1cfHAwJSoj\r\n",
		"a=zrtp-hash:1.10 abcdef1234567890\r\n",
		"a=fingerprint:sha-256 AA:BB:CC:DD\r\n",
	}
	for _, want := range checks {
		if !strings.Contains(rewritten, want) {
			t.Fatalf("missing expected line %q in:\n%s", want, rewritten)
		}
	}
}

func TestSdpRejectedVideoPortZeroPreserved(t *testing.T) {
	sdp := strings.Join([]string{
		"v=0",
		"o=101 1 1 IN IP4 100.64.0.5",
		"s=Talk",
		"c=IN IP4 100.64.0.5",
		"t=0 0",
		"m=audio 12000 RTP/AVP 0",
		"a=rtcp-mux",
		"m=video 0 RTP/AVP 98",
		"",
	}, "\r\n")

	rewritten := string(rewriteSdpEndpoints([]byte(sdp), sdpRewriteSpec{
		IP:    "127.0.0.1",
		Audio: &sdpMediaRewrite{Port: 31000, RtcpPort: 31001},
		Video: &sdpMediaRewrite{Port: 32000, RtcpPort: 32001},
	}))

	if !strings.Contains(rewritten, "m=audio 31000 RTP/AVP 0\r\n") {
		t.Fatalf("audio port not rewritten:\n%s", rewritten)
	}
	if strings.Contains(rewritten, "a=rtcp:31001") {
		t.Fatalf("should not inject a=rtcp when a=rtcp-mux is present:\n%s", rewritten)
	}
	if !strings.Contains(rewritten, "m=video 0 RTP/AVP 98\r\n") {
		t.Fatalf("rejected m=video 0 was erroneously rewritten:\n%s", rewritten)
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

func TestTailnetUdpBindAddr(t *testing.T) {
	got, err := tailnetUdpBindAddr("100.120.170.70")
	if err != nil || got != "100.120.170.70:0" {
		t.Fatalf("expected 100.120.170.70:0, got %q (err=%v)", got, err)
	}
	got, err = tailnetUdpBindAddr("  100.64.1.2 ")
	if err != nil || got != "100.64.1.2:0" {
		t.Fatalf("expected trimmed IPv4 bind addr, got %q (err=%v)", got, err)
	}
	if _, err := tailnetUdpBindAddr(""); err == nil {
		t.Fatalf("expected error for empty tailnet IP")
	}
	if _, err := tailnetUdpBindAddr("fd7a:115c:a1e0::1"); err == nil {
		t.Fatalf("expected error for IPv6 when binding udp4")
	}
}

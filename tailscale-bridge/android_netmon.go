//go:build android

package tsbridge

import (
	// Enables Android DNS via /dev/socket/dnsproxyd, Android CA roots, and fallback synthetic interface
	_ "tailscale.com/feature/androidbin"
	"tailscale.com/net/netmon"
)

func setAndroidDefaultRouteInterface(ifName string) {
	if ifName != "" {
		netmon.UpdateLastKnownDefaultRouteInterface(ifName)
	}
}

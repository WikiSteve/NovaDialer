//go:build android

package tsbridge

import "tailscale.com/net/netmon"

func setAndroidDefaultRouteInterface(ifName string) {
	if ifName != "" {
		netmon.UpdateLastKnownDefaultRouteInterface(ifName)
	}
}

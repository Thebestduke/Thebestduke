//go:build !windows

package main

import (
	"os"
	"os/exec"
	"strings"
)

func openBrowser(url string) {
	for _, c := range []string{"xdg-open", "open"} {
		if p, err := exec.LookPath(c); err == nil {
			exec.Command(p, url).Start()
			return
		}
	}
}

// arpLookup lee la tabla de vecinos de Linux.
func arpLookup(ip string) string {
	b, err := os.ReadFile("/proc/net/arp")
	if err != nil {
		return ""
	}
	for _, line := range strings.Split(string(b), "\n") {
		f := strings.Fields(line)
		if len(f) >= 4 && f[0] == ip && f[3] != "00:00:00:00:00:00" {
			return strings.ToLower(f[3])
		}
	}
	return ""
}

func autostartSupported() bool   { return false }
func autostartEnabled() bool     { return false }
func setAutostart(on bool) error { return nil }

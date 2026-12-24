package main

import (
	_ "embed"
	"fmt"
	"os"
	"path/filepath"
)

//go:embed agent.sh
var agentScript []byte

//go:embed guide.md
var guide []byte

// writeFiles puts what starting an agent needs beside the server.
func writeFiles() error {
	if err := os.WriteFile(filepath.Join(home(), "agent.sh"), agentScript, 0o700); err != nil {
		return err
	}
	return os.WriteFile(filepath.Join(home(), "guide.md"), guide, 0o600)
}

// profile is how to start a kind of pane. An agent that isn't installed is installed by its script first, in the pane.
func profile(kind string, args []string) ([]string, error) {
	bash := "/bin/bash"
	if p := os.Getenv("PREFIX"); p != "" {
		bash = p + "/bin/bash"
	}
	switch kind {
	case "shell":
		return []string{bash, "-l"}, nil
	case "ubuntu":
		return []string{bash, filepath.Join(home(), "agent.sh"), "shell"}, nil
	case "claude", "codex", "agy", "pi":
		return append([]string{bash, filepath.Join(home(), "agent.sh"), kind}, args...), nil
	}
	return nil, fmt.Errorf("unknown kind of pane: %s", plain(kind))
}

// installed says which agents are there.
func installed() map[string]bool {
	there := func(paths ...string) bool {
		for _, p := range paths {
			// Links: Ubuntu's lead somewhere only inside Ubuntu.
			if _, err := os.Lstat(p); err == nil {
				return true
			}
		}
		return false
	}
	pd := filepath.Join(os.Getenv("PREFIX"), "var/lib/proot-distro")
	return map[string]bool{
		"agy":    there(filepath.Join(os.Getenv("HOME"), ".local/bin/agy")),
		"claude": there(filepath.Join(pd, "containers/ubuntu/rootfs/root/.local/bin/claude"), filepath.Join(pd, "installed-rootfs/ubuntu/root/.local/bin/claude")),
		"codex":  there(filepath.Join(home(), "npm/codex/bin/codex")),
		"pi":     there(filepath.Join(home(), "npm/pi/bin/pi"), filepath.Join(os.Getenv("PREFIX"), "bin/pi")),
	}
}

//go:build !linux

package main

// adoptOrphans exists on Linux only; elsewhere (tests on a Mac) what detaches goes to init.
func adoptOrphans() error { return nil }

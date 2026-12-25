package main

import "syscall"

const prSetChildSubreaper = 36

// adoptOrphans makes this process the parent of every descendant whose own parent ends, in init's place.
func adoptOrphans() error {
	if _, _, e := syscall.RawSyscall(syscall.SYS_PRCTL, prSetChildSubreaper, 1, 0); e != 0 {
		return e
	}
	return nil
}

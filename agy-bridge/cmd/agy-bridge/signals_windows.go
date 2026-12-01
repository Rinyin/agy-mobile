//go:build windows

package main

import (
	"os"
	"os/signal"
	"syscall"
)

func notifyBridgeSignals(sigCh chan<- os.Signal) {
	signal.Notify(sigCh, os.Interrupt, syscall.SIGTERM)
}

func isReloadSignal(_ os.Signal) bool {
	return false
}

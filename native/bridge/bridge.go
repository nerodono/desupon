// Package bridge embeds Mihomo without opening a controller or proxy listening port.
package bridge

import (
	"errors"
	"os"
	"sync"
	"syscall"

	"github.com/metacubex/mihomo/component/dialer"
	C "github.com/metacubex/mihomo/constant"
)

// Protector excludes a socket from the Android VPN and binds it to the underlying network.
type Protector interface{ Protect(fd int32) bool }

var platformMu sync.RWMutex
var platform Protector

func init() {
	// Install once: changing a process-global function while a dial is in flight races.
	dialer.DefaultSocketHook = func(network, address string, c syscall.RawConn) error {
		platformMu.RLock()
		p := platform
		platformMu.RUnlock()
		return protectSocket(p, c)
	}
}

func protectSocket(p Protector, c syscall.RawConn) error {
	if p == nil {
		return nil
	}
	var err error
	if e := c.Control(func(fd uintptr) {
		if !p.Protect(int32(fd)) {
			err = errors.New("protect socket failed")
		}
	}); e != nil {
		return e
	}
	return err
}

func Versions() string { return "Mihomo " + C.Version }

// Setup never persists configuration, credentials or selector choices.
func Setup(basePath, cachePath string) error {
	if err := os.MkdirAll(basePath, 0700); err != nil {
		return err
	}
	C.SetHomeDir(basePath)
	return nil
}

func onGoroutine[T any](f func() T) T {
	done := make(chan T, 1)
	go func() { done <- f() }()
	return <-done
}

type result[T any] struct {
	value T
	err   error
}

func onGoroutineErr[T any](f func() (T, error)) (T, error) {
	r := onGoroutine(func() result[T] { v, err := f(); return result[T]{v, err} })
	return r.value, maskErr(r.err)
}
func onGoroutineError(f func() error) error {
	return onGoroutine(func() error { return maskErr(f()) })
}

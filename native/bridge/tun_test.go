package bridge

import (
	"os"
	"syscall"
	"testing"

	LC "github.com/metacubex/mihomo/listener/config"
	"github.com/metacubex/mihomo/listener/sing_tun"
	"github.com/metacubex/mihomo/tunnel"
	"golang.org/x/sys/unix"
)

func TestTunConstructorClosesTransferredDescriptorOnValidationFailure(t *testing.T) {
	r, w, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	defer w.Close()
	fd, err := syscall.Dup(int(r.Fd()))
	if err != nil {
		t.Fatal(err)
	}
	_, err = sing_tun.New(LC.Tun{FileDescriptor: fd, DNSMode: "invalid"}, tunnel.Tunnel)
	if err == nil {
		t.Fatal("invalid mode accepted")
	}
	if _, err := unix.FcntlInt(uintptr(fd), unix.F_GETFD, 0); err != syscall.EBADF {
		_ = syscall.Close(fd)
		t.Fatalf("transferred fd still open: %v", err)
	}
	if _, err := unix.FcntlInt(r.Fd(), unix.F_GETFD, 0); err != nil {
		t.Fatal("caller descriptor was closed", err)
	}
}

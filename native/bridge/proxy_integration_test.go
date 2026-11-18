package bridge

import (
	"encoding/binary"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"strconv"
	"sync/atomic"
	"testing"
	"time"
)

type countingProtector struct{ calls atomic.Int32 }

func (p *countingProtector) Protect(int32) bool { p.calls.Add(1); return true }

// A local SOCKS5 reference server exercises actual protocol handshakes and
// chained transports independently of Mihomo's outbound implementation.
func socksReference(t *testing.T) (int, *atomic.Int32) {
	t.Helper()
	listener, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { _ = listener.Close() })
	var requests atomic.Int32
	go func() {
		for {
			conn, err := listener.Accept()
			if err != nil {
				return
			}
			go func() {
				defer conn.Close()
				_ = conn.SetDeadline(time.Now().Add(10 * time.Second))
				var head [4]byte
				if _, err := io.ReadFull(conn, head[:2]); err != nil || head[0] != 5 {
					return
				}
				if _, err := io.CopyN(io.Discard, conn, int64(head[1])); err != nil {
					return
				}
				if _, err := conn.Write([]byte{5, 0}); err != nil {
					return
				}
				if _, err := io.ReadFull(conn, head[:]); err != nil || head[0] != 5 || head[1] != 1 {
					return
				}
				var host string
				switch head[3] {
				case 1, 4:
					size := 4
					if head[3] == 4 {
						size = 16
					}
					ip := make([]byte, size)
					if _, err := io.ReadFull(conn, ip); err != nil {
						return
					}
					host = net.IP(ip).String()
				case 3:
					if _, err := io.ReadFull(conn, head[:1]); err != nil {
						return
					}
					name := make([]byte, int(head[0]))
					if _, err := io.ReadFull(conn, name); err != nil {
						return
					}
					host = string(name)
				default:
					return
				}
				if _, err := io.ReadFull(conn, head[:2]); err != nil {
					return
				}
				port := binary.BigEndian.Uint16(head[:2])
				upstream, err := net.DialTimeout("tcp", net.JoinHostPort(host, strconv.Itoa(int(port))), time.Second)
				if err != nil {
					return
				}
				defer upstream.Close()
				requests.Add(1)
				if _, err := conn.Write([]byte{5, 0, 0, 1, 127, 0, 0, 1, 0, 0}); err != nil {
					return
				}
				done := make(chan struct{})
				go func() { _, _ = io.Copy(upstream, conn); _ = upstream.Close(); close(done) }()
				_, _ = io.Copy(conn, upstream)
				_ = conn.Close()
				<-done
			}()
		}
	}()
	return listener.Addr().(*net.TCPAddr).Port, &requests
}

func TestProtectedSOCKSChainProbe(t *testing.T) {
	port, requests := socksReference(t)
	target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(204) }))
	defer target.Close()
	config := fmt.Sprintf(`{"profile":{"store-selected":false,"store-fake-ip":false},"proxies":[
		{"name":"n-0000000000000001","type":"socks5","server":"127.0.0.1","port":%d,"dialer-proxy":"n-0000000000000001-1"},
		{"name":"n-0000000000000001-1","type":"socks5","server":"127.0.0.1","port":%d}]}`, port, port)
	protector := new(countingProtector)
	output, err := Probe(&ProbeRequest{NodesJSON: config, URL: target.URL, DNSCSV: "192.0.2.53", TimeoutMs: 2000}, protector)
	if err != nil {
		t.Fatal(err)
	}
	var results []probeNodeResult
	if err := json.Unmarshal([]byte(output), &results); err != nil {
		t.Fatal(err)
	}
	if len(results) != 1 || !results[0].OK || !results[0].Warm {
		t.Fatal(output)
	}
	if protector.calls.Load() == 0 {
		t.Fatal("probe bypassed Android socket protection")
	}
	if requests.Load() != 2 {
		t.Fatalf("expected two SOCKS handshakes for the chain, got %d", requests.Load())
	}
}

func TestLiveSOCKSProbeAndStopCancellation(t *testing.T) {
	port, _ := socksReference(t)
	started := make(chan struct{}, 1)
	target := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/stall" {
			started <- struct{}{}
			<-r.Context().Done()
			return
		}
		w.WriteHeader(204)
	}))
	defer target.Close()
	if err := Setup(t.TempDir(), t.TempDir()); err != nil {
		t.Fatal(err)
	}
	protector := new(countingProtector)
	engine := NewEngine(protector)
	defer engine.Close()
	config := fmt.Sprintf(`{"mode":"rule","dns":{"enable":false},"proxies":[{"name":"n-socks","type":"socks5","server":"127.0.0.1","port":%d}],"proxy-groups":[{"name":"proxy","type":"select","proxies":["n-socks"]}],"rules":["MATCH,proxy"]}`, port)
	if err := engine.Start(config, -1); err != nil {
		t.Fatal(err)
	}
	result, err := ProbeOutbound(engine, "n-socks", target.URL, 2000)
	if err != nil || !result.OK || !result.Warm {
		t.Fatalf("probe = %+v, error = %v", result, err)
	}
	if protector.calls.Load() == 0 {
		t.Fatal("live proxy bypassed Android socket protection")
	}
	if err := engine.ResetOutbound("n-socks"); err != nil {
		t.Fatal(err)
	}
	result, err = ProbeOutbound(engine, "n-socks", target.URL, 2000)
	if err != nil || !result.OK {
		t.Fatalf("probe after reset = %+v, error = %v", result, err)
	}
	done := make(chan struct{})
	go func() { _, _ = ProbeOutbound(engine, "n-socks", target.URL+"/stall", 30000); close(done) }()
	select {
	case <-started:
	case <-time.After(3 * time.Second):
		t.Fatal("probe did not reach server")
	}
	stopped := make(chan error, 1)
	go func() { stopped <- engine.Stop() }()
	select {
	case err := <-stopped:
		if err != nil {
			t.Fatal(err)
		}
	case <-time.After(3 * time.Second):
		t.Fatal("stopping waited for a live probe's network timeout")
	}
	select {
	case <-done:
	case <-time.After(3 * time.Second):
		t.Fatal("stopping did not cancel the live probe")
	}
}

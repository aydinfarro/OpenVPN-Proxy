package main

import (
	"io"
	"net"
	"net/netip"
	"os"
	"testing"
	"time"

	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
)

func endpoint(t *testing.T, local, dns string) (*tunnel, net.Conn) {
	t.Helper()
	v, fd := create(local, dns, 1500)
	if fd < 0 {
		t.Fatal("create")
	}
	f := os.NewFile(uintptr(fd), "test")
	c, err := net.FileConn(f)
	f.Close()
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close(); v.close() })
	return v, c
}

func TestProxyStream(t *testing.T) {
	for _, ips := range [][2]string{{"10.0.0.1", "10.0.0.2"}, {"fd00::1", "fd00::2"}} {
		t.Run(ips[0], func(t *testing.T) {
			client, a := endpoint(t, ips[0], ips[1])
			server, b := endpoint(t, ips[1], "")
			go io.Copy(a, b)
			go io.Copy(b, a)
			ip := netip.MustParseAddr(ips[1])
			l, err := gonet.ListenTCP(server.s, address(ip, 443), proto(ip))
			if err != nil {
				t.Fatal(err)
			}
			defer l.Close()
			go func() {
				c, err := l.Accept()
				if err != nil {
					return
				}
				defer c.Close()
				io.Copy(c, c)
			}()
			fd := client.dial(ips[1], 443)
			if fd < 0 {
				t.Fatal("connect")
			}
			f := os.NewFile(uintptr(fd), "stream")
			defer f.Close()
			if _, err = f.WriteString("ping"); err != nil {
				t.Fatal(err)
			}
			buf := make([]byte, 4)
			if _, err = io.ReadFull(f, buf); err != nil || string(buf) != "ping" {
				t.Fatal(err, string(buf))
			}
			client.cancel()
			if _, err = f.Read(buf); err != io.EOF {
				t.Fatal("stream still open", err)
			}
		})
	}
}

func TestDNSStaysInside(t *testing.T) {
	client, c := endpoint(t, "10.0.0.1", "10.0.0.9")
	c.SetReadDeadline(time.Now().Add(2 * time.Second))
	go client.lookup(client.ctx, "example.org.")
	buf := make([]byte, 1500)
	n, err := c.Read(buf)
	if err != nil || n < 28 || buf[9] != 17 || string(buf[16:20]) != "\x0a\x00\x00\x09" || buf[23] != 53 {
		t.Fatalf("expected DNS packet to tunnel resolver: %x %v", buf[:n], err)
	}
}

// Userspace IP endpoint for OpenVPN's packet descriptor. No Android routes.
package main

import "C"
import (
	"context"
	"io"
	"net"
	"net/netip"
	"os"
	"strings"
	"sync"
	"time"

	"golang.org/x/sys/unix"
	"gvisor.dev/gvisor/pkg/buffer"
	"gvisor.dev/gvisor/pkg/tcpip"
	"gvisor.dev/gvisor/pkg/tcpip/adapters/gonet"
	"gvisor.dev/gvisor/pkg/tcpip/header"
	"gvisor.dev/gvisor/pkg/tcpip/link/channel"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv4"
	"gvisor.dev/gvisor/pkg/tcpip/network/ipv6"
	"gvisor.dev/gvisor/pkg/tcpip/stack"
	"gvisor.dev/gvisor/pkg/tcpip/transport/tcp"
	"gvisor.dev/gvisor/pkg/tcpip/transport/udp"
)

func main() {}

type tunnel struct {
	ctx    context.Context
	cancel context.CancelFunc
	s      *stack.Stack
	link   *channel.Endpoint
	wire   net.Conn
	dns    []netip.Addr
}

func pair(kind int) (int, net.Conn, error) {
	fds, err := unix.Socketpair(unix.AF_UNIX, kind|unix.SOCK_CLOEXEC, 0)
	if err != nil {
		return -1, nil, err
	}
	f := os.NewFile(uintptr(fds[1]), "bridge")
	c, err := net.FileConn(f)
	f.Close()
	if err != nil {
		unix.Close(fds[0])
		return -1, nil, err
	}
	return fds[0], c, nil
}
func proto(ip netip.Addr) tcpip.NetworkProtocolNumber {
	if ip.Is4() {
		return ipv4.ProtocolNumber
	}
	return ipv6.ProtocolNumber
}
func address(ip netip.Addr, port uint16) tcpip.FullAddress {
	return tcpip.FullAddress{NIC: 1, Addr: tcpip.AddrFromSlice(ip.AsSlice()), Port: port}
}
func (t *tunnel) close() {
	t.cancel()
	t.wire.Close()
	t.s.Close()
	t.link.Close()
}
func create(local, dns string, mtu int) (*tunnel, int) {
	if mtu < 576 || mtu > 65535 {
		mtu = 1500
	}
	fd, c, err := pair(unix.SOCK_DGRAM)
	if err != nil {
		return nil, -1
	}
	ctx, cancel := context.WithCancel(context.Background())
	t := &tunnel{ctx: ctx, cancel: cancel, wire: c, link: channel.New(512, uint32(mtu), ""),
		s: stack.New(stack.Options{NetworkProtocols: []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol}, TransportProtocols: []stack.TransportProtocolFactory{tcp.NewProtocol, udp.NewProtocol}})}
	fail := func() (*tunnel, int) { t.close(); unix.Close(fd); return nil, -1 }
	if unix.SetNonblock(fd, true) != nil || t.s.CreateNIC(1, t.link) != nil {
		return fail()
	}
	families := map[bool]bool{}
	for _, raw := range strings.Fields(local) {
		ip, err := netip.ParseAddr(raw)
		if err != nil {
			return fail()
		}
		a := tcpip.ProtocolAddress{Protocol: proto(ip), AddressWithPrefix: address(ip, 0).Addr.WithPrefix()}
		if t.s.AddProtocolAddress(1, a, stack.AddressProperties{}) != nil {
			return fail()
		}
		subnet := header.IPv4EmptySubnet
		if ip.Is6() {
			subnet = header.IPv6EmptySubnet
		}
		families[ip.Is4()] = true
		t.s.AddRoute(tcpip.Route{Destination: subnet, NIC: 1})
	}
	if len(families) == 0 {
		return fail()
	}
	if dns == "" {
		dns = "1.1.1.1 2606:4700:4700::1111"
	}
	for _, raw := range strings.Fields(dns) {
		if ip, err := netip.ParseAddr(raw); err == nil && families[ip.Is4()] {
			t.dns = append(t.dns, ip)
		}
	}
	go t.receive()
	go t.send()
	return t, fd
}
func (t *tunnel) receive() {
	b := make([]byte, 65535)
	for {
		n, err := t.wire.Read(b)
		if err != nil {
			return
		}
		if n == 0 {
			continue
		}
		p := ipv4.ProtocolNumber
		switch b[0] >> 4 {
		case 4:
		case 6:
			p = ipv6.ProtocolNumber
		default:
			continue
		}
		pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{Payload: buffer.MakeWithData(append([]byte(nil), b[:n]...))})
		t.link.InjectInbound(p, pkt)
		pkt.DecRef()
	}
}
func (t *tunnel) send() {
	for {
		pkt := t.link.ReadContext(t.ctx)
		if pkt == nil {
			return
		}
		v := pkt.ToView()
		pkt.DecRef()
		_, err := t.wire.Write(v.AsSlice())
		v.Release()
		if err != nil {
			return
		}
	}
}

// Use only the virtual stack for DNS, including TCP retries.
func (t *tunnel) lookup(ctx context.Context, host string) []netip.Addr {
	if ip, err := netip.ParseAddr(host); err == nil {
		return []netip.Addr{ip}
	}
	for _, dns := range t.dns {
		resolver := net.Resolver{PreferGo: true, Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
			a := address(dns, 53)
			if network == "tcp" {
				return gonet.DialContextTCP(ctx, t.s, a, proto(dns))
			}
			return gonet.DialUDP(t.s, nil, &a, proto(dns))
		}}
		attempt, stop := context.WithTimeout(ctx, 4*time.Second)
		ips, err := resolver.LookupNetIP(attempt, "ip", host)
		stop()
		if err == nil {
			return ips
		}
	}
	return nil
}
func (t *tunnel) dial(host string, port uint16) int {
	ctx, cancel := context.WithTimeout(t.ctx, 12*time.Second)
	defer cancel()
	for _, ip := range t.lookup(ctx, host) {
		ip = ip.Unmap()
		if !ip.IsGlobalUnicast() {
			continue
		}
		remote, err := gonet.DialContextTCP(ctx, t.s, address(ip, port), proto(ip))
		if err != nil {
			continue
		}
		fd, local, err := pair(unix.SOCK_STREAM)
		if err != nil {
			remote.Close()
			return -1
		}
		go func() {
			defer remote.Close()
			defer local.Close()
			defer context.AfterFunc(t.ctx, func() { local.Close(); remote.Close() })()
			go func() { io.Copy(remote, local); remote.CloseWrite() }()
			io.Copy(local, remote)
		}()
		return fd
	}
	return -1
}

var mu sync.Mutex
var current *tunnel

//export startTunnel
func startTunnel(local, dns *C.char, mtu C.int) C.int {
	mu.Lock()
	defer mu.Unlock()
	if current != nil {
		current.close()
	}
	var fd int
	current, fd = create(C.GoString(local), C.GoString(dns), int(mtu))
	return C.int(fd)
}

//export stopTunnel
func stopTunnel() {
	mu.Lock()
	defer mu.Unlock()
	if current != nil {
		current.close()
		current = nil
	}
}

//export connectTunnel
func connectTunnel(host *C.char, port C.int) C.int {
	mu.Lock()
	t := current
	mu.Unlock()
	if t == nil {
		return -1
	}
	return C.int(t.dial(C.GoString(host), uint16(port)))
}

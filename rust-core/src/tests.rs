use super::*;
use protocol::{parse, Step};
use smoltcp::{socket::tcp, wire::IpAddress};
use std::io::{Read, Write};
use std::net::TcpStream;
use std::time::{Duration, Instant};

fn free_port() -> i32 {
    TcpListener::bind("127.0.0.1:0")
        .unwrap()
        .local_addr()
        .unwrap()
        .port() as i32
}
fn connect(port: i32) -> TcpStream {
    let c = TcpStream::connect(("127.0.0.1", port as u16)).unwrap();
    c.set_read_timeout(Some(Duration::from_secs(4))).unwrap();
    c
}
#[test]
fn rejects_partial_bind() {
    let (mut t, _) = Tunnel::create("10.0.0.1", "", 1500).unwrap();
    let taken = TcpListener::bind("127.0.0.1:0").unwrap();
    let p = free_port();
    assert!(t
        .listen(p, taken.local_addr().unwrap().port() as i32)
        .is_err());
    assert!(TcpStream::connect(("127.0.0.1", p as u16)).is_err());
}
#[test]
fn dns_uses_tunnel_and_stop_closes_pending_client() {
    let (mut t, wire) = Tunnel::create("10.1.0.2", "10.1.0.9", 1500).unwrap();
    wire.set_nonblocking(false).unwrap();
    wire.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
    let p = free_port();
    t.listen(0, p).unwrap();
    let mut c = connect(p);
    c.write_all(b"CONNECT example.org:443 HTTP/1.1\r\n\r\n")
        .unwrap();
    let mut packet = [0; 1500];
    let n = wire.recv(&mut packet).unwrap();
    assert!(n > 28);
    assert_eq!(&packet[16..20], &[10, 1, 0, 9]);
    assert_eq!(packet[9], 17);
    assert_eq!(packet[23], 53);
    drop(t);
    assert_eq!(c.read(&mut packet).unwrap(), 0);
}
#[test]
fn rejects_ambiguous_requests() {
    for line in [
        "Content-Length: 1\r\nContent-Length: 1",
        "Transfer-Encoding: chunked",
        "Host: a\r\nHost: b",
        "Content-Length: -5",
    ] {
        let mut data = format!("POST http://test.local/ HTTP/1.1\r\n{line}\r\n\r\n").into_bytes();
        assert!(matches!(
            parse(&mut Protocol::Http, &mut data),
            Step::Reject(_)
        ));
    }
}
#[test]
fn rewrites_forward_request() {
    let mut data=b"POST http://host.test:8080/a?b=c HTTP/1.1\r\nHost: wrong\r\nConnection: foo\r\nFoo: bar\r\nProxy-Authorization: secret\r\nContent-Length: 4\r\n\r\nbody".to_vec();
    let Step::Dial(req) = parse(&mut Protocol::Http, &mut data) else {
        panic!()
    };
    assert_eq!(req.prefix,b"POST /a?b=c HTTP/1.1\r\nHost: host.test:8080\r\nConnection: close\r\nContent-Length: 4\r\n\r\n");
    assert_eq!(req.remaining, Some(4));
    assert_eq!(data, b"body");
}
#[test]
fn rejects_udp_and_password_only() {
    assert!(matches!(
        parse(&mut Protocol::Greeting, &mut vec![5, 1, 2]),
        Step::Reject(_)
    ));
    assert!(matches!(
        parse(&mut Protocol::Socks, &mut vec![5, 3, 0, 1, 1]),
        Step::Reject(_)
    ));
}
fn exchange(local: &str, server: &str, http: bool) {
    let (mut t, fd) = Tunnel::create(local, "", 1500).unwrap();
    let ip = server.parse::<IpAddr>().unwrap();
    let mut peer = Engine::new(Wire { fd, mtu: 1500 }, &[ip], &[]).unwrap();
    let mut sock = tcp::Socket::new(
        tcp::SocketBuffer::new(vec![0; 65535]),
        tcp::SocketBuffer::new(vec![0; 65535]),
    );
    sock.listen((IpAddress::from(ip), 443)).unwrap();
    let h = peer.sockets.add(sock);
    let port = free_port();
    if http {
        t.listen(0, port).unwrap()
    } else {
        t.listen(port, 0).unwrap()
    }
    let mut client = connect(port);
    if http {
        client
            .write_all(format!("CONNECT [{ip}]:443 HTTP/1.1\r\n\r\nping").as_bytes())
            .unwrap()
    } else {
        client.write_all(&[5, 1, 0]).unwrap();
        let mut b = [0; 2];
        client.read_exact(&mut b).unwrap();
        assert_eq!(b, [5, 0]);
        client
            .write_all(&[5, 1, 0, 1, 10, 0, 0, 2, 1, 187])
            .unwrap();
        client.write_all(b"ping").unwrap()
    }
    let start = Instant::now();
    loop {
        assert!(
            start.elapsed() < Duration::from_secs(4),
            "server did not receive data"
        );
        let now = smoltcp::time::Instant::from_millis(start.elapsed().as_millis() as i64);
        peer.iface.poll(now, &mut peer.wire, &mut peer.sockets);
        let s = peer.sockets.get_mut::<tcp::Socket>(h);
        if s.recv_queue() >= 4 {
            let mut b = [0; 4];
            s.recv_slice(&mut b).unwrap();
            assert_eq!(&b, b"ping");
            s.send_slice(b"pong").unwrap();
            peer.iface.poll(now, &mut peer.wire, &mut peer.sockets);
            break;
        }
        thread::sleep(Duration::from_millis(2))
    }
    let mut expected = if http {
        b"HTTP/1.1 200 Connection Established\r\n\r\n".to_vec()
    } else {
        protocol::socks(0)
    };
    expected.extend(b"pong");
    let mut out = vec![0; expected.len()];
    client.read_exact(&mut out).unwrap();
    assert_eq!(out, expected);
    assert_eq!(
        t.worker.as_ref().unwrap().stats[1].load(Ordering::Relaxed),
        4
    );
    assert_eq!(
        t.worker.as_ref().unwrap().stats[2].load(Ordering::Relaxed),
        4
    );
}
#[test]
fn socks_ipv4() {
    exchange("10.0.0.1", "10.0.0.2", false)
}
#[test]
fn connect_ipv6() {
    exchange("fd00::1", "fd00::2", true)
}

#[test]
fn tunnel_dns_answer_selects_tcp_destination() {
    let (mut t, wire) = Tunnel::create("10.1.0.2", "10.1.0.9", 1500).unwrap();
    wire.set_nonblocking(false).unwrap();
    wire.set_read_timeout(Some(Duration::from_secs(3))).unwrap();
    let port = free_port();
    t.listen(port, 0).unwrap();
    let mut client = connect(port);
    client
        .write_all(b"\x05\x01\x00\x05\x01\x00\x03\x0bexample.org\x01\xbb")
        .unwrap();
    let mut buf = [0; 1500];
    let n = wire.recv(&mut buf).unwrap();
    let mut reply = buf[..n].to_vec();
    // In-memory DNS peer returning one A record for the original question.
    reply.extend([0xc0, 12, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 10, 1, 0, 7]);
    reply[30..32].copy_from_slice(&[0x81, 0x80]);
    reply[34..36].copy_from_slice(&[0, 1]);
    reply[12..16].copy_from_slice(&buf[16..20]);
    reply[16..20].copy_from_slice(&buf[12..16]);
    reply[20..22].copy_from_slice(&buf[22..24]);
    reply[22..24].copy_from_slice(&buf[20..22]);
    let len = reply.len() as u16;
    reply[24..26].copy_from_slice(&(len - 20).to_be_bytes());
    reply[26..28].fill(0);
    let mut ip = smoltcp::wire::Ipv4Packet::new_unchecked(&mut reply);
    ip.set_total_len(len);
    ip.fill_checksum();
    wire.send(&reply).unwrap();
    wire.recv(&mut buf).unwrap();
    assert_eq!(buf[9], 6);
    assert_eq!(&buf[16..20], &[10, 1, 0, 7]);
    assert_eq!(&buf[22..24], &[1, 187]);
}

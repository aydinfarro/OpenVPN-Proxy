use crate::protocol::{self, Protocol, Step};
use smoltcp::{
    iface::{Config, Interface, SocketHandle, SocketSet},
    phy::{self, Device, DeviceCapabilities, Medium},
    socket::{dns, tcp},
    time::{Duration, Instant},
    wire::{DnsQueryType, HardwareAddress, IpAddress, IpCidr},
};
use std::{
    io::{self, Read, Write},
    net::{IpAddr, TcpListener, TcpStream},
    os::{fd::AsRawFd, unix::net::UnixDatagram},
    sync::{
        atomic::{AtomicU64, Ordering::Relaxed},
        Arc,
    },
};

pub type Stats = [AtomicU64; 3];
pub struct Wire {
    pub fd: UnixDatagram,
    pub mtu: usize,
}
pub struct Rx(Vec<u8>);
pub struct Tx<'a>(&'a UnixDatagram);
impl phy::RxToken for Rx {
    fn consume<R, F: FnOnce(&[u8]) -> R>(self, f: F) -> R {
        f(&self.0)
    }
}
impl phy::TxToken for Tx<'_> {
    fn consume<R, F: FnOnce(&mut [u8]) -> R>(self, len: usize, f: F) -> R {
        let mut b = vec![0; len];
        let value = f(&mut b);
        let _ = self.0.send(&b);
        value
    }
}
impl Device for Wire {
    type RxToken<'a> = Rx;
    type TxToken<'a> = Tx<'a>;
    fn capabilities(&self) -> DeviceCapabilities {
        let mut c = DeviceCapabilities::default();
        c.medium = Medium::Ip;
        c.max_transmission_unit = self.mtu;
        c
    }
    fn receive(&mut self, _: Instant) -> Option<(Rx, Tx<'_>)> {
        let mut b = vec![0; self.mtu];
        let n = self.fd.recv(&mut b).ok()?;
        b.truncate(n);
        Some((Rx(b), Tx(&self.fd)))
    }
    fn transmit(&mut self, _: Instant) -> Option<Tx<'_>> {
        Some(Tx(&self.fd))
    }
}
pub struct Engine {
    pub wire: Wire,
    pub iface: Interface,
    pub sockets: SocketSet<'static>,
    dns: SocketHandle,
    v4: bool,
    v6: bool,
    next: u16,
}
enum Phase {
    Handshake,
    Resolving(dns::QueryHandle, bool),
    Connecting(SocketHandle),
    Streaming(SocketHandle),
    Closing,
}
struct Client {
    io: TcpStream,
    protocol: Protocol,
    phase: Phase,
    input: Vec<u8>,
    output: Vec<u8>,
    host: String,
    port: u16,
    remaining: Option<u64>,
    eof: bool,
    last: Instant,
}
impl Client {
    fn reject(&mut self) {
        self.output.extend(if self.protocol == Protocol::Socks {
            protocol::socks(4)
        } else {
            protocol::error("502 Bad Gateway")
        });
        self.phase = Phase::Closing;
    }
    fn wants_input(&self) -> bool {
        !self.eof
            && self.input.len() < 65536
            && self.remaining != Some(0)
            && matches!(self.phase, Phase::Handshake | Phase::Streaming(_))
    }
    fn read(&mut self, now: Instant) -> bool {
        if self.wants_input() {
            let mut buf = [0; 16384];
            match self.io.read(&mut buf) {
                Ok(0) => self.eof = true,
                Ok(n) => {
                    self.input.extend(&buf[..n]);
                    if !matches!(self.phase, Phase::Handshake) {
                        self.last = now
                    }
                }
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => (),
                Err(_) => return false,
            }
        }
        true
    }
    fn flush(&mut self, now: Instant) -> bool {
        if !self.output.is_empty() {
            match self.io.write(&self.output) {
                Ok(0) => return false,
                Ok(n) => {
                    self.output.drain(..n);
                    self.last = now
                }
                Err(e) if e.kind() == io::ErrorKind::WouldBlock => (),
                Err(_) => return false,
            }
        }
        !(matches!(self.phase, Phase::Closing) && self.output.is_empty())
    }
}
impl Engine {
    pub fn new(mut wire: Wire, local: &[IpAddr], servers: &[IpAddress]) -> io::Result<Self> {
        wire.fd.set_nonblocking(true)?;
        let mut config = Config::new(HardwareAddress::Ip);
        let mut seed = [0; 8];
        std::fs::File::open("/dev/urandom")?.read_exact(&mut seed)?;
        config.random_seed = u64::from_ne_bytes(seed);
        let mut iface = Interface::new(config, &mut wire, Instant::from_millis(0));
        let mut v4 = false;
        let mut v6 = false;
        for ip in local {
            let prefix = match ip {
                IpAddr::V4(a) => {
                    v4 = true;
                    let _ = iface.routes_mut().add_default_ipv4_route(*a);
                    32
                }
                IpAddr::V6(a) => {
                    v6 = true;
                    let _ = iface.routes_mut().add_default_ipv6_route(*a);
                    128
                }
            };
            iface.update_ip_addrs(|ips| {
                let _ = ips.push(IpCidr::new((*ip).into(), prefix));
            });
        }
        let mut sockets = SocketSet::new(vec![]);
        let dns = sockets.add(dns::Socket::new(servers, vec![]));
        Ok(Self {
            wire,
            iface,
            sockets,
            dns,
            v4,
            v6,
            next: 49152 + (u16::from_ne_bytes([seed[0], seed[1]]) % 16384),
        })
    }
    fn query(&mut self, c: &mut Client, v6: bool) {
        let kind = if v6 {
            DnsQueryType::Aaaa
        } else {
            DnsQueryType::A
        };
        match self.sockets.get_mut::<dns::Socket>(self.dns).start_query(
            self.iface.context(),
            &c.host,
            kind,
        ) {
            Ok(q) => c.phase = Phase::Resolving(q, v6),
            Err(_) => c.reject(),
        }
    }
    fn dial(&mut self, c: &mut Client, ip: IpAddr) {
        if ip.is_loopback()
            || ip.is_multicast()
            || ip.is_unspecified()
            || (ip.is_ipv4() && !self.v4)
            || (ip.is_ipv6() && !self.v6)
        {
            c.reject();
            return;
        }
        let mut s = tcp::Socket::new(
            tcp::SocketBuffer::new(vec![0; 65535]),
            tcp::SocketBuffer::new(vec![0; 65535]),
        );
        s.set_timeout(Some(Duration::from_secs(300)));
        s.set_nagle_enabled(false);
        self.next = self.next.wrapping_add(1).max(49152);
        if s.connect(
            self.iface.context(),
            (IpAddress::from(ip), c.port),
            self.next,
        )
        .is_err()
        {
            c.reject();
            return;
        }
        c.phase = Phase::Connecting(self.sockets.add(s));
    }
    fn step(&mut self, c: &mut Client, now: Instant, stats: &Stats) -> bool {
        if !c.read(now) {
            return false;
        }
        let age = now - c.last;
        if age
            >= Duration::from_secs(if matches!(c.phase, Phase::Streaming(_)) {
                300
            } else {
                15
            })
        {
            if matches!(c.phase, Phase::Resolving(..) | Phase::Connecting(_)) {
                self.remove(c, now);
                c.reject();
                c.last = now;
            } else {
                return false;
            }
        }
        match c.phase {
            Phase::Handshake => loop {
                match protocol::parse(&mut c.protocol, &mut c.input) {
                    Step::More => {
                        if c.eof {
                            return false;
                        }
                        break;
                    }
                    Step::Reply(b) => c.output.extend(b),
                    Step::Reject(b) => {
                        c.output.extend(b);
                        c.phase = Phase::Closing;
                        break;
                    }
                    Step::Dial(req) => {
                        c.host = req.host;
                        c.port = req.port;
                        c.last = now;
                        c.remaining = req
                            .remaining
                            .map(|n| n.saturating_add(req.prefix.len() as u64));
                        if !req.prefix.is_empty() {
                            c.input.splice(0..0, req.prefix);
                        }
                        if let Ok(ip) = c.host.parse::<IpAddr>() {
                            self.dial(c, ip.to_canonical())
                        } else {
                            self.query(c, !self.v4)
                        }
                        break;
                    }
                }
            },
            Phase::Resolving(q, v6) => {
                let answer = self
                    .sockets
                    .get_mut::<dns::Socket>(self.dns)
                    .get_query_result(q);
                match answer {
                    Ok(ips) if !ips.is_empty() => self.dial(c, ips[0].into()),
                    Err(dns::GetQueryResultError::Pending) => (),
                    _ if !v6 && self.v6 => self.query(c, true),
                    _ => c.reject(),
                }
            }
            Phase::Connecting(h) => {
                let socket = self.sockets.get::<tcp::Socket>(h);
                if matches!(
                    socket.state(),
                    tcp::State::Established | tcp::State::CloseWait
                ) {
                    if c.protocol == Protocol::Socks {
                        c.output.extend(protocol::socks(0))
                    } else if c.remaining.is_none() {
                        c.output
                            .extend(b"HTTP/1.1 200 Connection Established\r\n\r\n")
                    }
                    c.phase = Phase::Streaming(h);
                    c.last = now;
                } else if !socket.is_open() {
                    self.sockets.remove(h);
                    c.reject()
                }
            }
            Phase::Streaming(h) => {
                let s = self.sockets.get_mut::<tcp::Socket>(h);
                if s.can_send() && !c.input.is_empty() && c.remaining != Some(0) {
                    let limit = c.remaining.unwrap_or(u64::MAX).min(c.input.len() as u64) as usize;
                    let n = s.send_slice(&c.input[..limit]).unwrap_or(0);
                    c.input.drain(..n);
                    if let Some(left) = &mut c.remaining {
                        *left -= n as u64;
                    }
                    stats[1].fetch_add(n as u64, Relaxed);
                }
                if c.remaining == Some(0) || c.eof && c.input.is_empty() {
                    s.close()
                }
                if s.can_recv() && c.output.len() < 65536 {
                    let mut buf = [0; 16384];
                    let n = s.recv_slice(&mut buf).unwrap_or(0);
                    c.output.extend(&buf[..n]);
                    stats[2].fetch_add(n as u64, Relaxed);
                }
                if !s.may_recv() && c.output.is_empty() {
                    return false;
                }
            }
            Phase::Closing => (),
        }
        c.flush(now)
    }
    fn remove(&mut self, c: &Client, now: Instant) {
        match c.phase {
            Phase::Resolving(q, _) => self
                .sockets
                .get_mut::<dns::Socket>(self.dns)
                .cancel_query(q),
            Phase::Connecting(h) | Phase::Streaming(h) => {
                let socket = self.sockets.get_mut::<tcp::Socket>(h);
                if socket.state() == tcp::State::CloseWait {
                    socket.close()
                } else if socket.is_active() {
                    socket.abort()
                }
                self.iface
                    .poll_egress(now, &mut self.wire, &mut self.sockets);
                self.sockets.remove(h);
            }
            _ => (),
        }
    }
    pub fn run(
        mut self,
        listen: Vec<(TcpListener, Protocol)>,
        stop: UnixDatagram,
        stats: Arc<Stats>,
    ) {
        let start = std::time::Instant::now();
        let mut clients: Vec<Client> = vec![];
        let mut wait = vec![];
        let watch = |fd, events| libc::pollfd {
            fd,
            events,
            revents: 0,
        };
        loop {
            let now = Instant::from_millis(start.elapsed().as_millis() as i64);
            // Bound ingress work so continuous network traffic cannot starve stop or UI changes.
            for _ in 0..64 {
                if self
                    .iface
                    .poll_ingress_single(now, &mut self.wire, &mut self.sockets)
                    == smoltcp::iface::PollIngressSingleResult::None
                {
                    break;
                }
            }
            for (listener, p) in &listen {
                if clients.len() >= 32 {
                    break;
                }
                if let Ok((io, _)) = listener.accept() {
                    if io.set_nonblocking(true).is_err() {
                        continue;
                    }
                    let _ = io.set_nodelay(true);
                    clients.push(Client {
                        io,
                        protocol: *p,
                        phase: Phase::Handshake,
                        input: vec![],
                        output: vec![],
                        host: String::new(),
                        port: 0,
                        remaining: None,
                        eof: false,
                        last: now,
                    });
                }
            }
            clients.retain_mut(|c| {
                let keep = self.step(c, now, &stats);
                if !keep {
                    self.remove(c, now)
                }
                keep
            });
            stats[0].store(clients.len() as u64, Relaxed);
            self.iface
                .poll_egress(now, &mut self.wire, &mut self.sockets);
            wait.clear();
            wait.push(watch(stop.as_raw_fd(), libc::POLLIN));
            wait.push(watch(self.wire.fd.as_raw_fd(), libc::POLLIN));
            if clients.len() < 32 {
                for (l, _) in &listen {
                    wait.push(watch(l.as_raw_fd(), libc::POLLIN))
                }
            }
            let mut timeout = if clients.is_empty() { -1 } else { 1000 };
            for c in &clients {
                let mut events = 0;
                if c.wants_input() {
                    events |= libc::POLLIN
                }
                if !c.output.is_empty() {
                    events |= libc::POLLOUT
                }
                if events != 0 {
                    wait.push(watch(c.io.as_raw_fd(), events))
                }
                if let Phase::Streaming(h) = c.phase {
                    let s = self.sockets.get::<tcp::Socket>(h);
                    if (s.can_recv() && c.output.len() < 65536)
                        || (s.can_send() && !c.input.is_empty() && c.remaining != Some(0))
                    {
                        timeout = 0
                    }
                }
            }
            if let Some(d) = self.iface.poll_delay(now, &self.sockets) {
                timeout =
                    if timeout < 0 { 1000 } else { timeout }.min(d.total_millis().min(1000) as i32)
            }
            // All descriptors remain owned by this thread until poll returns.
            let n = unsafe { libc::poll(wait.as_mut_ptr(), wait.len() as _, timeout) };
            if wait[0].revents != 0
                || n < 0 && io::Error::last_os_error().kind() != io::ErrorKind::Interrupted
            {
                break;
            }
        }
    }
}

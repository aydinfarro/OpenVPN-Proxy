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

pub type Stats = [AtomicU64; 4];
// A single outstanding datagram provides backpressure without an unbounded queue.
// Do not give smoltcp a new TX token until OpenVPN has accepted the previous one.
pub struct Wire {
    pub fd: UnixDatagram,
    rx: Vec<u8>,
    tx: Vec<u8>,
    pending: usize,
    failed: bool,
}
impl Wire {
    pub fn new(fd: UnixDatagram, mtu: usize) -> Self {
        Self {
            fd,
            rx: vec![0; mtu],
            tx: vec![0; mtu],
            pending: 0,
            failed: false,
        }
    }
    pub(super) fn flush(&mut self) {
        if self.pending != 0 {
            send_packet(&self.fd, &self.tx, &mut self.pending, &mut self.failed);
        }
    }
}
fn send_packet(fd: &UnixDatagram, data: &[u8], pending: &mut usize, failed: &mut bool) {
    match fd.send(&data[..*pending]) {
        Ok(n) if n == *pending => *pending = 0,
        Err(e) if transient(&e) => (),
        _ => *failed = true,
    }
}
fn transient(e: &io::Error) -> bool {
    matches!(
        e.kind(),
        io::ErrorKind::WouldBlock | io::ErrorKind::Interrupted
    )
}
pub struct Rx<'a>(&'a [u8]);
pub struct Tx<'a>(
    &'a UnixDatagram,
    &'a mut Vec<u8>,
    &'a mut usize,
    &'a mut bool,
);
impl phy::RxToken for Rx<'_> {
    fn consume<R, F: FnOnce(&[u8]) -> R>(self, f: F) -> R {
        f(self.0)
    }
}
impl phy::TxToken for Tx<'_> {
    fn consume<R, F: FnOnce(&mut [u8]) -> R>(self, len: usize, f: F) -> R {
        let Self(fd, buf, pending, failed) = self;
        if buf.len() < len {
            buf.resize(len, 0)
        }
        let value = f(&mut buf[..len]);
        *pending = len;
        send_packet(fd, buf, pending, failed);
        value
    }
}
impl Device for Wire {
    type RxToken<'a> = Rx<'a>;
    type TxToken<'a> = Tx<'a>;
    fn capabilities(&self) -> DeviceCapabilities {
        let mut c = DeviceCapabilities::default();
        c.medium = Medium::Ip;
        c.max_transmission_unit = self.rx.len();
        c
    }
    fn receive(&mut self, _: Instant) -> Option<(Rx<'_>, Tx<'_>)> {
        if self.pending != 0 || self.failed {
            return None;
        }
        match self.fd.recv(&mut self.rx) {
            Ok(n) => Some((
                Rx(&self.rx[..n]),
                Tx(&self.fd, &mut self.tx, &mut self.pending, &mut self.failed),
            )),
            Err(e) => {
                self.failed = !transient(&e);
                None
            }
        }
    }
    fn transmit(&mut self, _: Instant) -> Option<Tx<'_>> {
        if self.pending != 0 || self.failed {
            return None;
        }
        Some(Tx(
            &self.fd,
            &mut self.tx,
            &mut self.pending,
            &mut self.failed,
        ))
    }
}
// Keep a larger receive window for the first few downloads. At 32 streams
// the aggregate TCP buffer budget is 18 MiB, independent of traffic volume.
const WINDOW: usize = 256 * 1024;
const LARGE_WINDOWS: usize = 8;
pub struct Engine {
    pub filter_ads: bool,
    pub wire: Wire,
    pub iface: Interface,
    pub sockets: SocketSet<'static>,
    dns: SocketHandle,
    v4: bool,
    v6: bool,
    next: u16,
    large_windows: usize,
}
enum Phase {
    Handshake,
    Resolving(dns::QueryHandle),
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
    candidates: Vec<IpAddr>,
    try_v6: bool,
    attempted: Instant,
    readable: bool,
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
    fn read_handshake(&mut self) -> bool {
        if self.readable && self.wants_input() {
            let mut buf = [0; 16384];
            match self.io.read(&mut buf) {
                Ok(0) => self.eof = true,
                Ok(n) => {
                    self.input.extend(&buf[..n]);
                }
                Err(e) if transient(&e) => (),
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
                Err(e) if transient(&e) => (),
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
            large_windows: 0,
            filter_ads: false,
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
            Ok(q) => c.phase = Phase::Resolving(q),
            Err(_) => c.reject(),
        }
    }
    // Only attempt another address before acknowledging CONNECT. No user bytes
    // have entered the network yet, so a failed handshake cannot replay data.
    fn next_address(&mut self, c: &mut Client, now: Instant) {
        while let Some(ip) = c.candidates.pop() {
            let ip = ip.to_canonical();
            if !self.valid_destination(ip) {
                continue;
            }
            c.attempted = now;
            self.dial(c, ip);
            return;
        }
        if c.try_v6 {
            c.try_v6 = false;
            self.query(c, true)
        } else {
            c.reject()
        }
    }
    fn valid_destination(&self, ip: IpAddr) -> bool {
        !ip.is_loopback()
            && !ip.is_multicast()
            && !ip.is_unspecified()
            && if ip.is_ipv4() { self.v4 } else { self.v6 }
    }
    fn dial(&mut self, c: &mut Client, ip: IpAddr) {
        let large = self.large_windows < LARGE_WINDOWS;
        let rx_size = if large { 2 * WINDOW } else { WINDOW };
        let mut s = tcp::Socket::new(
            tcp::SocketBuffer::new(vec![0; rx_size]),
            tcp::SocketBuffer::new(vec![0; WINDOW]),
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
        self.large_windows += usize::from(large);
        c.phase = Phase::Connecting(self.sockets.add(s));
    }
    fn step(&mut self, c: &mut Client, now: Instant, stats: &Stats) -> bool {
        if matches!(c.phase, Phase::Handshake) && c.readable && !c.read_handshake() {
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
            // An unrelated busy stream must not repeatedly scan a partial HTTP header.
            Phase::Handshake if !c.readable => (),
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
                        if self.filter_ads && crate::filter::blocked(&req.host) {
                            stats[3].fetch_add(1, Relaxed);
                            c.output.extend(if c.protocol == Protocol::Socks {
                                protocol::socks(2)
                            } else {
                                protocol::error("403 Forbidden")
                            });
                            c.phase = Phase::Closing;
                            break;
                        }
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
                            c.candidates.push(ip);
                            self.next_address(c, now)
                        } else {
                            c.try_v6 = self.v4 && self.v6;
                            self.query(c, !self.v4)
                        }
                        break;
                    }
                }
            },
            Phase::Resolving(q) => {
                let answer = self
                    .sockets
                    .get_mut::<dns::Socket>(self.dns)
                    .get_query_result(q);
                match answer {
                    Ok(ips) => {
                        c.candidates
                            .extend(ips.iter().rev().copied().map(IpAddr::from));
                        self.next_address(c, now)
                    }
                    Err(dns::GetQueryResultError::Pending) => (),
                    _ => self.next_address(c, now),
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
                } else if !socket.is_open()
                    || ((!c.candidates.is_empty() || c.try_v6)
                        && now - c.attempted >= Duration::from_secs(3))
                {
                    self.remove(c, now);
                    self.next_address(c, now);
                }
            }
            Phase::Streaming(h) => {
                let s = self.sockets.get_mut::<tcp::Socket>(h);
                // Only negotiation and bytes pipelined with the handshake use staging
                // buffers. After that, transfer directly into/out of the TCP ring buffers.
                if s.can_send()
                    && !c.eof
                    && c.remaining != Some(0)
                    && (c.readable || !c.input.is_empty())
                {
                    let limit = c.remaining.unwrap_or(u64::MAX).min(65536) as usize;
                    let result = if !c.input.is_empty() {
                        let n = s
                            .send_slice(&c.input[..limit.min(c.input.len())])
                            .unwrap_or(0);
                        c.input.drain(..n);
                        Ok(n)
                    } else {
                        let Ok(result) = s.send(|buf| {
                            let end = limit.min(buf.len());
                            let result = c.io.read(&mut buf[..end]);
                            (result.as_ref().copied().unwrap_or(0), result)
                        }) else {
                            return false;
                        };
                        result
                    };
                    match result {
                        Ok(0) => c.eof = true,
                        Ok(n) => {
                            if let Some(left) = &mut c.remaining {
                                *left -= n as u64
                            }
                            stats[1].fetch_add(n as u64, Relaxed);
                            c.last = now;
                        }
                        Err(e) if transient(&e) => (),
                        Err(_) => return false,
                    }
                }
                if c.remaining == Some(0) || c.eof && c.input.is_empty() {
                    s.close()
                }
                if s.can_recv() && c.output.is_empty() {
                    let Ok(result) = s.recv(|buf| {
                        let result = c.io.write(&buf[..buf.len().min(65536)]);
                        (result.as_ref().copied().unwrap_or(0), result)
                    }) else {
                        return false;
                    };
                    match result {
                        Ok(0) => return false,
                        Ok(n) => {
                            stats[2].fetch_add(n as u64, Relaxed);
                            c.last = now;
                        }
                        Err(e) if transient(&e) => (),
                        Err(_) => return false,
                    }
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
            Phase::Resolving(q) => self
                .sockets
                .get_mut::<dns::Socket>(self.dns)
                .cancel_query(q),
            Phase::Connecting(h) | Phase::Streaming(h) => {
                let socket = self.sockets.get_mut::<tcp::Socket>(h);
                if socket.recv_capacity() > WINDOW {
                    self.large_windows -= 1;
                }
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
        mut listen: Vec<(TcpListener, Protocol)>,
        stop: UnixDatagram,
        stats: Arc<Stats>,
    ) {
        let start = std::time::Instant::now();
        let mut clients: Vec<Client> = vec![];
        let mut wait = Vec::with_capacity(36);
        let mut ready = vec![false; listen.len()];
        let watch = |fd, events| libc::pollfd {
            fd,
            events,
            revents: 0,
        };
        loop {
            let now = Instant::from_millis(start.elapsed().as_millis() as i64);
            self.wire.flush();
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
            // Alternate the preferred listener when both protocols are saturated.
            if clients.len() == 31 && listen.len() == 2 {
                listen.swap(0, 1);
                ready.swap(0, 1);
            }
            // Only accept after poll signals an incoming connection. Bulk transfers
            // otherwise pay for two failed accept syscalls per pass.
            for ((listener, p), &pending) in listen.iter().zip(&ready) {
                if !pending {
                    continue;
                }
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
                        candidates: Vec::new(),
                        try_v6: false,
                        attempted: now,
                        readable: true,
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
            // Drain a bounded burst without a poll syscall for every TCP segment.
            for _ in 0..16 {
                if self
                    .iface
                    .poll_egress(now, &mut self.wire, &mut self.sockets)
                    == smoltcp::iface::PollResult::None
                {
                    break;
                }
            }
            if self.wire.failed {
                break;
            }
            wait.clear();
            wait.push(watch(stop.as_raw_fd(), libc::POLLIN));
            wait.push(watch(
                self.wire.fd.as_raw_fd(),
                if self.wire.pending != 0 {
                    libc::POLLOUT
                } else {
                    libc::POLLIN
                },
            ));
            if clients.len() < 32 {
                for (l, _) in &listen {
                    wait.push(watch(l.as_raw_fd(), libc::POLLIN))
                }
            }
            let mut timeout = if clients.is_empty() { -1 } else { 1000 };
            let first_client = wait.len();
            for c in &clients {
                let mut events = 0;
                if !c.output.is_empty() {
                    events |= libc::POLLOUT
                }
                // Wake at the fallback deadline even if TCP retransmission is idle.
                if matches!(c.phase, Phase::Connecting(_)) && (!c.candidates.is_empty() || c.try_v6)
                {
                    timeout = timeout
                        .min(3000u64.saturating_sub((now - c.attempted).total_millis()) as i32);
                }
                if let Phase::Streaming(h) = c.phase {
                    let s = self.sockets.get::<tcp::Socket>(h);
                    if s.can_recv() {
                        events |= libc::POLLOUT
                    }
                    if s.can_send() && !c.eof && c.remaining != Some(0) {
                        if c.input.is_empty() {
                            events |= libc::POLLIN
                        } else {
                            timeout = 0
                        }
                    }
                } else if c.wants_input() {
                    events |= libc::POLLIN
                }
                // Keep one entry per client so readiness maps directly to the next pass.
                wait.push(watch(
                    if events == 0 { -1 } else { c.io.as_raw_fd() },
                    events,
                ));
            }
            if self.wire.pending == 0 {
                if let Some(d) = self.iface.poll_delay(now, &self.sockets) {
                    timeout = if timeout < 0 { 1000 } else { timeout }
                        .min(d.total_millis().min(1000) as i32)
                }
            }
            // All descriptors remain owned by this thread until poll returns.
            let n = unsafe { libc::poll(wait.as_mut_ptr(), wait.len() as _, timeout) };
            ready.fill(false);
            for (flag, pfd) in ready.iter_mut().zip(&wait[2..first_client]) {
                *flag = pfd.revents & libc::POLLIN != 0;
            }
            for (client, pfd) in clients.iter_mut().zip(&wait[first_client..]) {
                client.readable = pfd.revents & (libc::POLLIN | libc::POLLERR | libc::POLLHUP) != 0;
            }
            if wait[0].revents != 0
                || n < 0 && io::Error::last_os_error().kind() != io::ErrorKind::Interrupted
            {
                break;
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use smoltcp::phy::TxToken;

    #[test]
    fn backpressure_retries_the_exact_packet() {
        let (a, b) = UnixDatagram::pair().unwrap();
        a.set_nonblocking(true).unwrap();
        b.set_nonblocking(true).unwrap();
        let mut wire = Wire::new(a, 1500);
        let mut count = 0;
        while wire.fd.send(&[1; 1500]).is_ok() {
            count += 1;
        }
        assert!(count > 0);
        let now = Instant::from_millis(0);
        wire.transmit(now).unwrap().consume(1500, |buf| buf.fill(7));
        assert!(wire.transmit(now).is_none());
        let mut packet = [0; 1500];
        for _ in 0..count {
            b.recv(&mut packet).unwrap();
        }
        wire.flush();
        assert_eq!(b.recv(&mut packet).unwrap(), 1500);
        assert_eq!(packet, [7; 1500]);
        assert!(wire.transmit(now).is_some());
    }
}

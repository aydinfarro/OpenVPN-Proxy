mod engine;
mod filter;
mod protocol;

use engine::{Engine, Stats, Wire};
use protocol::Protocol;
use std::{
    ffi::{c_char, CStr},
    io,
    net::{IpAddr, TcpListener},
    os::{fd::IntoRawFd, unix::net::UnixDatagram},
    sync::{atomic::Ordering, Arc, Mutex},
    thread::{self, JoinHandle},
};

struct Worker {
    stop: UnixDatagram,
    handle: Option<JoinHandle<()>>,
    stats: Arc<Stats>,
}
impl Drop for Worker {
    fn drop(&mut self) {
        let _ = self.stop.send(&[1]);
        if let Some(thread) = self.handle.take() {
            let _ = thread.join();
        }
    }
}
struct Tunnel {
    wire: UnixDatagram,
    local: Vec<IpAddr>,
    dns: Vec<smoltcp::wire::IpAddress>,
    mtu: usize,
    worker: Option<Worker>,
}
impl Tunnel {
    fn create(local: &str, dns: &str, mtu: i32) -> io::Result<(Self, UnixDatagram)> {
        let local: Vec<IpAddr> = local
            .split_whitespace()
            .map(str::parse)
            .collect::<Result<_, _>>()
            .map_err(|_| io::ErrorKind::InvalidInput)?;
        if local.is_empty()
            || local.len() > 2
            || local
                .iter()
                .any(|a| a.is_unspecified() || a.is_multicast() || a.is_loopback())
        {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        let dns = if dns.trim().is_empty() {
            "1.1.1.1 2606:4700:4700::1111"
        } else {
            dns
        };
        let dns = dns
            .split_whitespace()
            .filter_map(|s| s.parse::<IpAddr>().ok())
            .filter(|ip| local.iter().any(|l| ip.is_ipv4() == l.is_ipv4()))
            .map(Into::into)
            .collect();
        let (wire, fd) = UnixDatagram::pair()?;
        fd.set_nonblocking(true)?;
        let mtu = if (576..=65535).contains(&mtu) {
            mtu as usize
        } else {
            1500
        };
        Ok((
            Self {
                wire,
                local,
                dns,
                mtu,
                worker: None,
            },
            fd,
        ))
    }
    #[cfg(test)]
    fn listen(&mut self, socks: i32, http: i32) -> io::Result<()> {
        self.listen_filtered(socks, http, false)
    }
    fn listen_filtered(&mut self, socks: i32, http: i32, filter: bool) -> io::Result<()> {
        self.worker = None;
        let mut listeners = vec![];
        for (port, protocol) in [(socks, Protocol::Greeting), (http, Protocol::Http)] {
            if port == 0 {
                continue;
            }
            if !(1024..=65535).contains(&port) {
                return Err(io::ErrorKind::InvalidInput.into());
            }
            let l = TcpListener::bind(("127.0.0.1", port as u16))?;
            l.set_nonblocking(true)?;
            listeners.push((l, protocol));
        }
        if listeners.is_empty() {
            return Err(io::ErrorKind::InvalidInput.into());
        }
        let mut engine = Engine::new(
            Wire::new(self.wire.try_clone()?, self.mtu),
            &self.local,
            &self.dns,
        )?;
        engine.filter_ads = filter;
        let (tx, rx) = UnixDatagram::pair()?;
        let stats = Arc::new(Stats::default());
        let counters = stats.clone();
        let handle = thread::Builder::new()
            .name("proxy".into())
            .spawn(move || engine.run(listeners, rx, counters))?;
        self.worker = Some(Worker {
            stop: tx,
            handle: Some(handle),
            stats,
        });
        Ok(())
    }
}
static TUNNEL: Mutex<Option<Tunnel>> = Mutex::new(None);

// SAFETY: JNI keeps both modified UTF-8 strings alive through this call.
// Only numeric IP addresses and ASCII whitespace are accepted.
#[no_mangle]
unsafe extern "C" fn packet_start(local: *const c_char, dns: *const c_char, mtu: i32) -> i32 {
    let mut state = TUNNEL.lock().unwrap();
    *state = None;
    let (Ok(a), Ok(b)) = (CStr::from_ptr(local).to_str(), CStr::from_ptr(dns).to_str()) else {
        return -1;
    };
    let Ok((t, fd)) = Tunnel::create(a, b, mtu) else {
        return -1;
    };
    *state = Some(t);
    fd.into_raw_fd()
}
#[no_mangle]
extern "C" fn packet_listen(socks: i32, http: i32, filter: i32) -> i32 {
    TUNNEL
        .lock()
        .unwrap()
        .as_mut()
        .is_some_and(|t| t.listen_filtered(socks, http, filter != 0).is_ok()) as i32
}
#[no_mangle]
extern "C" fn packet_stop(all: i32) {
    let mut state = TUNNEL.lock().unwrap();
    if all != 0 {
        *state = None
    } else if let Some(t) = state.as_mut() {
        t.worker = None
    }
}
#[no_mangle]
extern "C" fn packet_stat(index: i32) -> i64 {
    let state = TUNNEL.lock().unwrap();
    let Some(w) = state.as_ref().and_then(|t| t.worker.as_ref()) else {
        return -1;
    };
    if w.handle.as_ref().is_none_or(JoinHandle::is_finished) {
        return -1;
    }
    w.stats
        .get(index as usize)
        .map_or(-1, |v| v.load(Ordering::Relaxed) as i64)
}

#[cfg(test)]
mod tests;

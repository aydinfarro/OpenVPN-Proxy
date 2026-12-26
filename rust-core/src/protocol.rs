//! Incremental SOCKS5 and HTTP parsing. Leave pipelined tunnel bytes intact.
use std::net::{Ipv4Addr, Ipv6Addr};

#[derive(Clone, Copy, PartialEq)]
pub enum Protocol {
    Greeting,
    Socks,
    Http,
}
pub struct Request {
    pub host: String,
    pub port: u16,
    pub remaining: Option<u64>,
    pub prefix: Vec<u8>,
}
pub enum Step {
    More,
    Reply(Vec<u8>),
    Dial(Request),
    Reject(Vec<u8>),
}
pub fn socks(code: u8) -> Vec<u8> {
    vec![5, code, 0, 1, 0, 0, 0, 0, 0, 0]
}
pub fn error(code: &str) -> Vec<u8> {
    format!("HTTP/1.1 {code}\r\nConnection: close\r\nContent-Length: 0\r\n\r\n").into_bytes()
}
pub fn parse(protocol: &mut Protocol, data: &mut Vec<u8>) -> Step {
    use Step::*;
    match protocol {
        Protocol::Greeting => {
            if data.len() < 2 {
                return More;
            }
            let n = data[1] as usize + 2;
            if data.len() < n {
                return More;
            }
            if data[0] != 5 || !data[2..n].contains(&0) {
                return Reject(vec![5, 255]);
            }
            data.drain(..n);
            *protocol = Protocol::Socks;
            Reply(vec![5, 0])
        }
        Protocol::Socks => {
            if data.len() < 5 {
                return More;
            }
            if data[0] != 5 || data[2] != 0 {
                return Reject(socks(1));
            }
            if data[1] != 1 {
                return Reject(socks(7));
            }
            let end = match data[3] {
                1 => 8,
                4 => 20,
                3 if data[4] > 0 => 5 + data[4] as usize,
                _ => return Reject(socks(8)),
            };
            if data.len() < end + 2 {
                return More;
            }
            let host = match data[3] {
                1 => Ipv4Addr::new(data[4], data[5], data[6], data[7]).to_string(),
                4 => Ipv6Addr::from(<[u8; 16]>::try_from(&data[4..20]).unwrap()).to_string(),
                _ if data[5..end].iter().all(u8::is_ascii_graphic) => {
                    String::from_utf8_lossy(&data[5..end]).into_owned()
                }
                _ => return Reject(socks(8)),
            };
            let port = u16::from_be_bytes([data[end], data[end + 1]]);
            if port == 0 {
                return Reject(socks(1));
            }
            data.drain(..end + 2);
            Dial(Request {
                host,
                port,
                remaining: None,
                prefix: vec![],
            })
        }
        Protocol::Http => {
            let Some(pos) = data.windows(4).position(|w| w == b"\r\n\r\n") else {
                return if data.len() >= 32768 {
                    Reject(error("431 Headers Too Large"))
                } else {
                    More
                };
            };
            if pos + 4 > 32768 {
                return Reject(error("431 Headers Too Large"));
            }
            let raw: Vec<_> = data.drain(..pos + 4).collect();
            match http_request(&raw) {
                Ok(req) => Dial(req),
                Err(code) => Reject(error(code)),
            }
        }
    }
}

fn http_request(raw: &[u8]) -> Result<Request, &'static str> {
    const BAD: &str = "400 Bad Request";
    if raw
        .split(|b| *b == 10)
        .skip(1)
        .any(|line| line.starts_with(b" ") || line.starts_with(b"\t"))
        || raw.windows(2).any(|w| w[1] == 10 && w[0] != 13)
    {
        return Err(BAD);
    }
    let mut headers = [httparse::EMPTY_HEADER; 128];
    let mut req = httparse::Request::new(&mut headers);
    if !req.parse(raw).map_err(|_| BAD)?.is_complete() {
        return Err(BAD);
    }
    let method = req.method.ok_or(BAD)?;
    let target = req.path.ok_or(BAD)?;
    if target.contains('#') || target.contains('@') && method == "CONNECT" {
        return Err(BAD);
    }
    let mut length = None;
    let mut had_host = false;
    let mut strip = Vec::new();
    for h in req.headers.iter() {
        match h.name.to_ascii_lowercase().as_str() {
            "transfer-encoding" => return Err("501 Transfer Encoding Not Supported"),
            "expect" => return Err("417 Expectation Failed"),
            "host" => {
                if had_host {
                    return Err(BAD);
                }
                had_host = true
            }
            "content-length" => {
                if length.is_some() || !h.value.iter().all(u8::is_ascii_digit) {
                    return Err(BAD);
                }
                length = Some(
                    std::str::from_utf8(h.value)
                        .map_err(|_| BAD)?
                        .parse::<u64>()
                        .map_err(|_| BAD)?,
                )
            }
            "connection" => strip.extend(
                std::str::from_utf8(h.value)
                    .map_err(|_| BAD)?
                    .split(',')
                    .map(|s| s.trim().to_ascii_lowercase()),
            ),
            _ => (),
        }
    }
    let connect = method == "CONNECT";
    let uri = target.parse::<http::Uri>().map_err(|_| BAD)?;
    let authority = uri.authority().ok_or(BAD)?;
    if authority.as_str().contains('@') || authority.as_str().ends_with(':') {
        return Err(BAD);
    }
    let host = authority.host().trim_matches(['[', ']']).to_string();
    let explicit = authority
        .as_str()
        .strip_prefix(authority.host())
        .ok_or(BAD)?;
    if !explicit.is_empty() && authority.port_u16().is_none() {
        return Err(BAD);
    }
    let port = authority.port_u16().unwrap_or(80);
    if host.is_empty() || port == 0 {
        return Err(BAD);
    }
    if connect {
        if uri.scheme().is_some()
            || uri.path_and_query().is_some()
            || explicit.is_empty()
            || length.unwrap_or_default() != 0
        {
            return Err(BAD);
        }
        return Ok(Request {
            host,
            port,
            remaining: None,
            prefix: vec![],
        });
    }
    if !matches!(
        method,
        "GET" | "POST" | "PUT" | "PATCH" | "DELETE" | "HEAD" | "OPTIONS"
    ) {
        return Err("405 Method Not Allowed");
    }
    if uri.scheme_str() != Some("http") {
        return Err(BAD);
    }
    let path = uri.path_and_query().map_or("/", |p| p.as_str());
    let mut prefix =
        format!("{method} {path} HTTP/1.1\r\nHost: {authority}\r\nConnection: close\r\n")
            .into_bytes();
    for h in req.headers.iter() {
        let key = h.name.to_ascii_lowercase();
        if matches!(
            key.as_str(),
            "host"
                | "proxy-authorization"
                | "proxy-connection"
                | "connection"
                | "te"
                | "trailer"
                | "upgrade"
                | "keep-alive"
                | "content-length"
        ) || strip.contains(&key)
        {
            continue;
        }
        prefix.extend(h.name.as_bytes());
        prefix.extend(b": ");
        prefix.extend(h.value);
        prefix.extend(b"\r\n");
    }
    if let Some(size) = length {
        prefix.extend(format!("Content-Length: {size}\r\n").as_bytes())
    }
    prefix.extend(b"\r\n");
    Ok(Request {
        host,
        port,
        remaining: Some(length.unwrap_or_default()),
        prefix,
    })
}

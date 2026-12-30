//! The way out: straight, or through a proxy, and over IPv4 only if that is wanted. Set once, before anything is asked.
use std::net::{IpAddr, Ipv4Addr};
use std::sync::OnceLock;

static WAY: OnceLock<Way> = OnceLock::new();

#[derive(Clone, Debug, Default, PartialEq, Eq)]
pub struct Way { pub proxy: Option<Proxy>, pub v4: bool }

/// One without a name and a password: the browser engine can't be given those.
#[derive(Clone, Debug, PartialEq, Eq)]
pub struct Proxy { pub socks: bool, pub host: String, pub port: u16 }

impl Proxy {
    /// `http://host:port` and `socks5://host:port`; without either word it is http.
    pub fn read(s: &str) -> Option<Self> {
        let (kind, rest) = s.trim().split_once("://").unwrap_or(("http", s.trim()));
        let socks = match kind.to_lowercase().as_str() { "http" => false, "socks5" | "socks5h" => true, _ => return None };
        let (host, port) = rest.strip_suffix('/').unwrap_or(rest).rsplit_once(':')?;
        let plain = |h: &str| !h.is_empty() && h.len() < 254 && h.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'.' || b == b'-');
        let six = host.strip_prefix('[').and_then(|h| h.strip_suffix(']')).is_some_and(|h| h.parse::<std::net::Ipv6Addr>().is_ok());
        let port = port.parse::<u16>().ok().filter(|p| *p > 0)?;
        (plain(host) || six).then(|| Self { socks, host: host.to_owned(), port })
    }

    pub fn said(&self) -> String { format!("{}://{}:{}", if self.socks { "socks5" } else { "http" }, self.host, self.port) }

    /// (socks5h: the proxy looks names up too, so what is watched isn't told to the name server here)
    fn address(&self) -> String { if self.socks { self.said().replacen("socks5", "socks5h", 1) } else { self.said() } }
}

pub fn set(way: Way) { let _ = WAY.set(way); }

pub fn way() -> Way { WAY.get().cloned().unwrap_or_default() }

/// A computer in the same home (or this one): a proxy out there doesn't lead to it.
pub fn near(host: &str) -> bool {
    let h = host.trim_start_matches('[').trim_end_matches(']');
    match h.parse::<IpAddr>() {
        Ok(IpAddr::V4(a)) => a.is_loopback() || a.is_private() || a.is_link_local(),
        Ok(IpAddr::V6(a)) => a.is_loopback() || (a.segments()[0] & 0xfe00) == 0xfc00 || (a.segments()[0] & 0xffc0) == 0xfe80,
        Err(_) => !h.contains('.') || [".local", ".lan", ".home", ".internal", ".home.arpa"].iter().any(|e| h.ends_with(e)),
    }
}

/// Every question of this program goes out through one of these.
pub fn client() -> reqwest::ClientBuilder {
    let way = way();
    let mut b = reqwest::Client::builder();
    if let Some(p) = &way.proxy {
        match reqwest::Proxy::all(p.address()) { Ok(p) => b = b.proxy(p), Err(e) => crate::log::log!("[net] {e}") }
    }
    if way.v4 { b = b.local_address(IpAddr::V4(Ipv4Addr::UNSPECIFIED)); }
    b
}

#[cfg(test)]
mod tests {
    use super::{Proxy, near};

    #[test]
    fn what_is_at_home() {
        for h in ["192.168.0.5", "10.1.2.3", "127.0.0.1", "[fd00::1]", "[::1]", "nas", "tube.local", "tube.home.arpa"] { assert!(near(h), "{h}"); }
        for h in ["tube.example.com", "8.8.8.8", "[2606:4700::1]"] { assert!(!near(h), "{h}"); }
    }

    #[test]
    fn a_proxy_as_people_write_it() {
        let of = |s: &str| Proxy::read(s).map(|p| p.said());
        assert_eq!(of("127.0.0.1:8080").as_deref(), Some("http://127.0.0.1:8080"));
        assert_eq!(of(" SOCKS5://my-box.lan:1080/ ").as_deref(), Some("socks5://my-box.lan:1080"));
        assert_eq!(of("http://[::1]:3128").as_deref(), Some("http://[::1]:3128"));
        assert_eq!(Proxy::read("socks5://a:1").unwrap().address(), "socks5h://a:1");
        for bad in ["", "host", "host:0", "host:99999", "ftp://host:1", "http://me:pw@host:1", "http://a b:1", "http://a:1/x", "http://a:1 --x"] {
            assert_eq!(of(bad), None, "{bad}");
        }
    }
}

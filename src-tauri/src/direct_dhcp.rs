//! Direct-link Mini-DHCPv4 responder for Windows APIPA (`169.254.0.0/16`) Ethernet links.
//!
//! Why: Standard non-root Android does not implement RFC 3927 IPv4LL (APIPA) when directly
//! wired to a PC via a USB-C Ethernet dock without a router, yet Android's `DhcpClient`
//! actively broadcasts `DHCPDISCOVER`. When Windows has a physical Ethernet adapter with an
//! APIPA address and NO default gateway, this responder answers strictly on that adapter so
//! Android receives a same-`/16` `169.254.x.z` IPv4 address without enabling Android tethering
//! and without adding any default gateway on Windows.

use serde::Serialize;
use std::collections::{HashMap, HashSet};
use std::net::Ipv4Addr;
use std::sync::{Arc, Mutex, OnceLock};
use std::time::{Duration, Instant};

#[cfg_attr(not(windows), allow(dead_code))]
pub const DHCP_SERVER_PORT: u16 = 67;
#[cfg_attr(not(windows), allow(dead_code))]
pub const DHCP_CLIENT_PORT: u16 = 68;
pub const DHCP_MAGIC_COOKIE: [u8; 4] = [99, 130, 83, 99];
pub const IF_TYPE_ETHERNET_CSMACD: u32 = 6;

pub const DHCP_DISCOVER: u8 = 1;
pub const DHCP_OFFER: u8 = 2;
pub const DHCP_REQUEST: u8 = 3;
pub const DHCP_DECLINE: u8 = 4;
pub const DHCP_ACK: u8 = 5;
pub const DHCP_NAK: u8 = 6;
pub const DHCP_RELEASE: u8 = 7;
pub const DHCP_INFORM: u8 = 8;

const LEASE_TIME_SECS: u32 = 3600;
const RENEW_TIME_SECS: u32 = 1800;
const REBIND_TIME_SECS: u32 = 3150;
const MIN_BOOTP_LEN: usize = 240;
const MIN_REPLY_LEN: usize = 300;

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct AdapterDescriptor {
    pub friendly_name: String,
    pub description: String,
    pub if_type: u32,
    pub oper_up: bool,
    pub ipv4_addrs: Vec<Ipv4Addr>,
    pub has_ipv4_gateway: bool,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DhcpRequest {
    pub xid: [u8; 4],
    pub flags: u16,
    pub ciaddr: Ipv4Addr,
    pub chaddr: [u8; 6],
    pub msg_type: u8,
    pub requested_ip: Option<Ipv4Addr>,
    pub server_id: Option<Ipv4Addr>,
    pub hostname: Option<String>,
}

#[derive(Clone, Debug)]
pub struct Lease {
    pub ip: Ipv4Addr,
    pub hostname: Option<String>,
    pub expires_at: Instant,
}

#[derive(Clone, Debug, PartialEq, Eq)]
pub struct DhcpReply {
    pub bytes: Vec<u8>,
    pub msg_type: u8,
    pub broadcast: bool,
    pub unicast_target: Option<Ipv4Addr>,
    pub acked_ip: Option<Ipv4Addr>,
}

#[derive(Clone, Debug, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct ActiveDhcpAdapter {
    pub name: String,
    pub ip: String,
}

#[derive(Clone, Debug, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct LeasedPeerInfo {
    pub ip: String,
    pub mac: String,
    pub hostname: String,
    pub server_ip: String,
}

#[derive(Clone, Debug, Default, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct DirectDhcpStatus {
    pub supported: bool,
    pub active_adapters: Vec<ActiveDhcpAdapter>,
    pub leased_peers: Vec<LeasedPeerInfo>,
    pub last_error: Option<String>,
}

pub fn is_virtual_adapter_name(name: &str) -> bool {
    let lower = name.trim().to_ascii_lowercase();
    if lower.is_empty() {
        return false;
    }
    const VIRTUAL_KEYWORDS: &[&str] = &[
        "vethernet",
        "wsl",
        "hyper-v",
        "vmnet",
        "vmware",
        "virtualbox",
        "vbox",
        "virtual",
        "docker",
        "tailscale",
        "wireguard",
        "zerotier",
        "loopback",
        "bluetooth",
        "npcap",
        "wintun",
        "tap-",
        "tun",
        "teredo",
        "isatap",
        "sangfor",
        "easyconnect",
        "anyconnect",
    ];
    VIRTUAL_KEYWORDS.iter().any(|kw| lower.contains(kw))
}

/// Strict safety guard: ONLY select operational physical Ethernet adapters that have
/// ONLY APIPA (`169.254.0.0/16`) IPv4 address(es) and ZERO IPv4 default gateways.
/// Never runs on office/home LAN adapters or virtual interfaces.
pub fn select_apipa_dhcp_adapters(adapters: &[AdapterDescriptor]) -> Vec<(String, Ipv4Addr)> {
    let mut selected = Vec::new();
    let mut seen_ips = HashSet::new();
    for adapter in adapters {
        if !adapter.oper_up {
            continue;
        }
        if adapter.if_type != IF_TYPE_ETHERNET_CSMACD {
            continue;
        }
        if adapter.has_ipv4_gateway {
            continue;
        }
        if is_virtual_adapter_name(&adapter.friendly_name)
            || is_virtual_adapter_name(&adapter.description)
        {
            continue;
        }
        let usable: Vec<Ipv4Addr> = adapter
            .ipv4_addrs
            .iter()
            .copied()
            .filter(|ip| crate::network::usable_ipv4(*ip))
            .collect();
        if usable.is_empty() {
            continue;
        }
        // If this adapter has ANY non-link-local IPv4 (e.g. office LAN / DHCP / static RFC1918),
        // it is NOT an isolated APIPA direct-connect link.
        if !usable.iter().all(|ip| ip.is_link_local()) {
            continue;
        }
        let ip = usable[0];
        if seen_ips.insert(ip) {
            let label = if adapter.friendly_name.trim().is_empty() {
                adapter.description.clone()
            } else {
                adapter.friendly_name.clone()
            };
            selected.push((label, ip));
        }
    }
    selected
}

pub fn parse_dhcp_request(buf: &[u8]) -> Option<DhcpRequest> {
    if buf.len() < MIN_BOOTP_LEN {
        return None;
    }
    // op == BOOTREQUEST (1), htype == Ethernet (1), hlen == 6
    if buf[0] != 1 || buf[1] != 1 || buf[2] != 6 {
        return None;
    }
    if buf[236..240] != DHCP_MAGIC_COOKIE {
        return None;
    }
    let xid = [buf[4], buf[5], buf[6], buf[7]];
    let flags = u16::from_be_bytes([buf[10], buf[11]]);
    let ciaddr = Ipv4Addr::new(buf[12], buf[13], buf[14], buf[15]);
    let chaddr = [buf[28], buf[29], buf[30], buf[31], buf[32], buf[33]];

    let mut msg_type = None;
    let mut requested_ip = None;
    let mut server_id = None;
    let mut hostname = None;

    let mut idx = 240usize;
    while idx < buf.len() {
        let code = buf[idx];
        idx += 1;
        if code == 0 {
            continue; // Pad
        }
        if code == 255 {
            break; // End
        }
        if idx >= buf.len() {
            break;
        }
        let len = buf[idx] as usize;
        idx += 1;
        if idx + len > buf.len() {
            break;
        }
        let val = &buf[idx..idx + len];
        idx += len;

        match code {
            53 if len == 1 => msg_type = Some(val[0]),
            50 if len == 4 => requested_ip = Some(Ipv4Addr::new(val[0], val[1], val[2], val[3])),
            54 if len == 4 => server_id = Some(Ipv4Addr::new(val[0], val[1], val[2], val[3])),
            12 if len > 0 => {
                let clean: String = String::from_utf8_lossy(val)
                    .chars()
                    .filter(|c| !c.is_control())
                    .take(64)
                    .collect();
                if !clean.is_empty() {
                    hostname = Some(clean);
                }
            }
            _ => {}
        }
    }

    Some(DhcpRequest {
        xid,
        flags,
        ciaddr,
        chaddr,
        msg_type: msg_type?,
        requested_ip,
        server_id,
        hostname,
    })
}

/// Check if an IPv4 is inside the valid RFC 3927 allocatable host range `169.254.1.1 ..= 169.254.254.254`.
pub fn is_valid_apipa_host(ip: Ipv4Addr) -> bool {
    let o = ip.octets();
    o[0] == 169 && o[1] == 254 && (1..=254).contains(&o[2]) && (1..=254).contains(&o[3])
}

pub fn allocate_peer_ip(
    server_ip: Ipv4Addr,
    mac: [u8; 6],
    hostname: Option<String>,
    leases: &mut HashMap<[u8; 6], Lease>,
    now: Instant,
) -> Ipv4Addr {
    leases.retain(|_, lease| lease.expires_at > now);
    let expires_at = now + Duration::from_secs(u64::from(LEASE_TIME_SECS));

    if let Some(existing) = leases.get_mut(&mac) {
        if is_valid_apipa_host(existing.ip) && existing.ip != server_ip {
            existing.expires_at = expires_at;
            if hostname.is_some() {
                existing.hostname = hostname;
            }
            return existing.ip;
        }
    }

    let in_use: HashSet<Ipv4Addr> = leases
        .iter()
        .filter(|(m, _)| **m != mac)
        .map(|(_, l)| l.ip)
        .collect();

    // Deterministic FNV-1a mix of MAC into (1..=254, 2..=254)
    let mut hash: u32 = 2166136261;
    for b in mac {
        hash ^= u32::from(b);
        hash = hash.wrapping_mul(16777619);
    }
    let base_o3 = ((hash >> 8) % 254) as u8 + 1;
    let base_o4 = (hash % 253) as u8 + 2;

    let mut chosen = Ipv4Addr::new(169, 254, 10, 20);
    for step in 0..512u32 {
        let o3 = (((u32::from(base_o3) - 1) + (step / 253)) % 254) as u8 + 1;
        let o4 = (((u32::from(base_o4) - 2) + (step % 253)) % 253) as u8 + 2;
        let candidate = Ipv4Addr::new(169, 254, o3, o4);
        if candidate != server_ip && !in_use.contains(&candidate) {
            chosen = candidate;
            break;
        }
    }

    leases.insert(
        mac,
        Lease {
            ip: chosen,
            hostname,
            expires_at,
        },
    );
    chosen
}

pub fn build_dhcp_reply(
    req: &DhcpRequest,
    msg_type: u8,
    yiaddr: Ipv4Addr,
    server_ip: Ipv4Addr,
) -> Vec<u8> {
    let mut out = vec![0u8; MIN_BOOTP_LEN];
    out[0] = 2; // BOOTREPLY
    out[1] = 1; // Ethernet
    out[2] = 6; // MAC length
    out[4..8].copy_from_slice(&req.xid);
    // Echo flags; set broadcast bit on initial bootstrap replies so client receives before IP config
    let reply_flags = if req.ciaddr.is_unspecified() {
        req.flags | 0x8000
    } else {
        req.flags
    };
    out[10..12].copy_from_slice(&reply_flags.to_be_bytes());
    out[16..20].copy_from_slice(&yiaddr.octets());
    out[20..24].copy_from_slice(&server_ip.octets());
    out[28..34].copy_from_slice(&req.chaddr);
    out[236..240].copy_from_slice(&DHCP_MAGIC_COOKIE);

    // Option 53: DHCP Message Type
    out.extend_from_slice(&[53, 1, msg_type]);
    // Option 54: Server Identifier
    out.extend_from_slice(&[54, 4]);
    out.extend_from_slice(&server_ip.octets());

    if msg_type == DHCP_OFFER || msg_type == DHCP_ACK {
        // Option 51: IP Address Lease Time
        out.extend_from_slice(&[51, 4]);
        out.extend_from_slice(&LEASE_TIME_SECS.to_be_bytes());
        // Option 58: Renewal (T1)
        out.extend_from_slice(&[58, 4]);
        out.extend_from_slice(&RENEW_TIME_SECS.to_be_bytes());
        // Option 59: Rebinding (T2)
        out.extend_from_slice(&[59, 4]);
        out.extend_from_slice(&REBIND_TIME_SECS.to_be_bytes());
        // Option 1: Subnet Mask (RFC 3927 /16)
        out.extend_from_slice(&[1, 4, 255, 255, 0, 0]);
        // Option 28: Broadcast Address
        out.extend_from_slice(&[28, 4, 169, 254, 255, 255]);
        // Option 3: Router & Option 6: DNS -> Windows APIPA IP so Android IpClient finishes provisioning
        out.extend_from_slice(&[3, 4]);
        out.extend_from_slice(&server_ip.octets());
        out.extend_from_slice(&[6, 4]);
        out.extend_from_slice(&server_ip.octets());
    }

    // Option 255: End
    out.push(255);
    if out.len() < MIN_REPLY_LEN {
        out.resize(MIN_REPLY_LEN, 0);
    }
    out
}

pub fn handle_dhcp_packet(
    buf: &[u8],
    server_ip: Ipv4Addr,
    leases: &mut HashMap<[u8; 6], Lease>,
    now: Instant,
) -> Option<DhcpReply> {
    let req = parse_dhcp_request(buf)?;
    match req.msg_type {
        DHCP_DISCOVER => {
            let offer_ip = allocate_peer_ip(server_ip, req.chaddr, req.hostname.clone(), leases, now);
            Some(DhcpReply {
                bytes: build_dhcp_reply(&req, DHCP_OFFER, offer_ip, server_ip),
                msg_type: DHCP_OFFER,
                broadcast: true,
                unicast_target: None,
                acked_ip: None,
            })
        }
        DHCP_REQUEST => {
            if let Some(sid) = req.server_id {
                if sid != server_ip {
                    return None;
                }
            }
            leases.retain(|_, lease| lease.expires_at > now);
            let desired = req
                .requested_ip
                .or_else(|| (!req.ciaddr.is_unspecified()).then_some(req.ciaddr));

            let lease_ip = match desired {
                Some(ip) => {
                    let taken_by_other = leases.iter().any(|(m, l)| *m != req.chaddr && l.ip == ip);
                    if !is_valid_apipa_host(ip) || ip == server_ip || taken_by_other {
                        return Some(DhcpReply {
                            bytes: build_dhcp_reply(&req, DHCP_NAK, Ipv4Addr::UNSPECIFIED, server_ip),
                            msg_type: DHCP_NAK,
                            broadcast: true,
                            unicast_target: None,
                            acked_ip: None,
                        });
                    }
                    leases.insert(
                        req.chaddr,
                        Lease {
                            ip,
                            hostname: req.hostname.clone(),
                            expires_at: now + Duration::from_secs(u64::from(LEASE_TIME_SECS)),
                        },
                    );
                    ip
                }
                None => allocate_peer_ip(server_ip, req.chaddr, req.hostname.clone(), leases, now),
            };

            let unicast_target = if !req.ciaddr.is_unspecified() && (req.flags & 0x8000) == 0 {
                Some(req.ciaddr)
            } else {
                None
            };
            Some(DhcpReply {
                bytes: build_dhcp_reply(&req, DHCP_ACK, lease_ip, server_ip),
                msg_type: DHCP_ACK,
                broadcast: unicast_target.is_none(),
                unicast_target,
                acked_ip: Some(lease_ip),
            })
        }
        DHCP_RELEASE | DHCP_DECLINE => {
            leases.remove(&req.chaddr);
            None
        }
        DHCP_INFORM => None,
        _ => None,
    }
}

#[cfg_attr(not(windows), allow(dead_code))]
pub fn format_mac(mac: [u8; 6]) -> String {
    format!(
        "{:02x}:{:02x}:{:02x}:{:02x}:{:02x}:{:02x}",
        mac[0], mac[1], mac[2], mac[3], mac[4], mac[5]
    )
}

#[derive(Default)]
struct SharedState {
    active_adapters: Vec<ActiveDhcpAdapter>,
    leased_peers: HashMap<[u8; 6], LeasedPeerInfo>,
    last_error: Option<String>,
}

static SHARED: OnceLock<Arc<Mutex<SharedState>>> = OnceLock::new();

fn shared() -> Arc<Mutex<SharedState>> {
    SHARED
        .get_or_init(|| Arc::new(Mutex::new(SharedState::default())))
        .clone()
}

pub fn status() -> DirectDhcpStatus {
    let guard = shared();
    let st = guard.lock().unwrap_or_else(|e| e.into_inner());
    let mut peers: Vec<LeasedPeerInfo> = st.leased_peers.values().cloned().collect();
    peers.sort_by(|a, b| a.ip.cmp(&b.ip));
    DirectDhcpStatus {
        supported: cfg!(windows),
        active_adapters: st.active_adapters.clone(),
        leased_peers: peers,
        last_error: st.last_error.clone(),
    }
}

#[cfg(windows)]
fn wide_ptr_to_string(ptr: *const u16) -> String {
    if ptr.is_null() {
        return String::new();
    }
    let mut len = 0usize;
    // SAFETY: Windows guarantees PWSTR fields in IP_ADAPTER_ADDRESSES_LH are NUL-terminated.
    while len < 1024 && unsafe { *ptr.add(len) } != 0 {
        len += 1;
    }
    let slice = unsafe { std::slice::from_raw_parts(ptr, len) };
    String::from_utf16_lossy(slice)
}

#[cfg(windows)]
fn sockaddr_to_ipv4(sa: windows_sys::Win32::Networking::WinSock::SOCKET_ADDRESS) -> Option<Ipv4Addr> {
    use std::mem;
    use windows_sys::Win32::Networking::WinSock::{AF_INET, SOCKADDR_IN};
    if sa.lpSockaddr.is_null() || (sa.iSockaddrLength as usize) < mem::size_of::<SOCKADDR_IN>() {
        return None;
    }
    // SAFETY: length checked above; SOCKADDR_IN begins with sin_family.
    let family = unsafe { (*sa.lpSockaddr).sa_family };
    if family != AF_INET {
        return None;
    }
    let sin = unsafe { *(sa.lpSockaddr as *const SOCKADDR_IN) };
    let raw = unsafe { sin.sin_addr.S_un.S_addr };
    Some(Ipv4Addr::from(raw.to_ne_bytes()))
}

#[cfg(windows)]
fn enumerate_windows_adapters() -> Result<Vec<AdapterDescriptor>, String> {
    use std::ptr;
    use windows_sys::Win32::Foundation::{ERROR_BUFFER_OVERFLOW, NO_ERROR};
    use windows_sys::Win32::NetworkManagement::IpHelper::{
        GetAdaptersAddresses, GAA_FLAG_INCLUDE_GATEWAYS, GAA_FLAG_SKIP_ANYCAST,
        GAA_FLAG_SKIP_DNS_INFO, IP_ADAPTER_ADDRESSES_LH,
    };
    use windows_sys::Win32::NetworkManagement::Ndis::IfOperStatusUp;
    use windows_sys::Win32::Networking::WinSock::AF_INET;

    let flags = GAA_FLAG_INCLUDE_GATEWAYS | GAA_FLAG_SKIP_ANYCAST | GAA_FLAG_SKIP_DNS_INFO;
    let mut size: u32 = 32 * 1024;
    for _ in 0..4 {
        if size as usize > 16 * 1024 * 1024 {
            return Err("Adapter buffer too large".into());
        }
        let mut buf = vec![0u64; (size as usize).div_ceil(std::mem::size_of::<u64>())];
        size = (buf.len() * std::mem::size_of::<u64>()) as u32;
        let ptr_head = buf.as_mut_ptr().cast::<IP_ADAPTER_ADDRESSES_LH>();
        // SAFETY: aligned buffer of `size` bytes passed to Win32 GetAdaptersAddresses.
        let rc = unsafe { GetAdaptersAddresses(u32::from(AF_INET), flags, ptr::null(), ptr_head, &mut size) };
        if rc == ERROR_BUFFER_OVERFLOW {
            continue;
        }
        if rc != NO_ERROR {
            return Err(format!("GetAdaptersAddresses failed: {}", rc));
        }

        let mut list = Vec::new();
        let mut cur = ptr_head;
        while !cur.is_null() {
            // SAFETY: GetAdaptersAddresses returns a valid linked list within `buf`.
            let adapter = unsafe { &*cur };
            let mut ipv4_addrs = Vec::new();
            let mut ucur = adapter.FirstUnicastAddress;
            while !ucur.is_null() {
                let uni = unsafe { &*ucur };
                if let Some(ip) = sockaddr_to_ipv4(uni.Address) {
                    ipv4_addrs.push(ip);
                }
                ucur = uni.Next;
            }

            let mut has_ipv4_gateway = false;
            let mut gcur = adapter.FirstGatewayAddress;
            while !gcur.is_null() {
                let gw = unsafe { &*gcur };
                if let Some(ip) = sockaddr_to_ipv4(gw.Address) {
                    if !ip.is_unspecified() {
                        has_ipv4_gateway = true;
                        break;
                    }
                }
                gcur = gw.Next;
            }

            list.push(AdapterDescriptor {
                friendly_name: wide_ptr_to_string(adapter.FriendlyName as *const u16),
                description: wide_ptr_to_string(adapter.Description as *const u16),
                if_type: adapter.IfType,
                oper_up: adapter.OperStatus == IfOperStatusUp,
                ipv4_addrs,
                has_ipv4_gateway,
            });
            cur = adapter.Next;
        }
        return Ok(list);
    }
    Err("Adapter list kept changing".into())
}

#[cfg(windows)]
fn bind_dhcp_socket(server_ip: Ipv4Addr) -> std::io::Result<std::net::UdpSocket> {
    use socket2::{Domain, Protocol, SockAddr, Socket, Type};
    use std::net::{SocketAddr, SocketAddrV4};
    let sock = Socket::new(Domain::IPV4, Type::DGRAM, Some(Protocol::UDP))?;
    sock.set_reuse_address(true)?;
    sock.set_broadcast(true)?;
    let addr = SockAddr::from(SocketAddr::V4(SocketAddrV4::new(server_ip, DHCP_SERVER_PORT)));
    sock.bind(&addr)?;
    let std_sock: std::net::UdpSocket = sock.into();
    std_sock.set_read_timeout(Some(Duration::from_secs(1)))?;
    Ok(std_sock)
}

#[cfg(windows)]
pub fn start(on_lease_ack: Arc<dyn Fn(Ipv4Addr, Ipv4Addr) + Send + Sync>) {
    use std::net::SocketAddrV4;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::thread;

    let shared_state = shared();
    thread::spawn(move || {
        let mut workers: HashMap<Ipv4Addr, (String, Arc<AtomicBool>)> = HashMap::new();
        let mut backoff_until: HashMap<Ipv4Addr, Instant> = HashMap::new();

        loop {
            let eligible = match enumerate_windows_adapters() {
                Ok(adapters) => select_apipa_dhcp_adapters(&adapters),
                Err(err) => {
                    shared_state.lock().unwrap_or_else(|e| e.into_inner()).last_error = Some(err);
                    Vec::new()
                }
            };
            let eligible_map: HashMap<Ipv4Addr, String> =
                eligible.into_iter().map(|(name, ip)| (ip, name)).collect();

            // Stop workers for adapters that vanished or gained a router/gateway.
            workers.retain(|ip, (_, stop)| {
                if eligible_map.contains_key(ip) {
                    true
                } else {
                    stop.store(true, Ordering::Relaxed);
                    false
                }
            });
            backoff_until.retain(|ip, _| eligible_map.contains_key(ip));

            let now = Instant::now();
            for (ip, name) in &eligible_map {
                if workers.contains_key(ip) {
                    continue;
                }
                if backoff_until.get(ip).is_some_and(|until| *until > now) {
                    continue;
                }
                match bind_dhcp_socket(*ip) {
                    Ok(socket) => {
                        let stop = Arc::new(AtomicBool::new(false));
                        workers.insert(*ip, (name.clone(), stop.clone()));
                        {
                            let mut st = shared_state.lock().unwrap_or_else(|e| e.into_inner());
                            st.last_error = None;
                        }
                        let server_ip = *ip;
                        let st_worker = shared_state.clone();
                        let ack_cb = on_lease_ack.clone();
                        thread::spawn(move || {
                            let mut leases: HashMap<[u8; 6], Lease> = HashMap::new();
                            let mut buf = [0u8; 1500];
                            while !stop.load(Ordering::Relaxed) {
                                let Ok((len, _src)) = socket.recv_from(&mut buf) else {
                                    continue;
                                };
                                let now = Instant::now();
                                if let Some(reply) = handle_dhcp_packet(&buf[..len], server_ip, &mut leases, now) {
                                    let target = match reply.unicast_target {
                                        Some(u) if !reply.broadcast => SocketAddrV4::new(u, DHCP_CLIENT_PORT),
                                        _ => SocketAddrV4::new(Ipv4Addr::BROADCAST, DHCP_CLIENT_PORT),
                                    };
                                    let _ = socket.send_to(&reply.bytes, target);
                                    if let Some(peer_ip) = reply.acked_ip {
                                        if let Some(req) = parse_dhcp_request(&buf[..len]) {
                                            let mac_str = format_mac(req.chaddr);
                                            let peer = LeasedPeerInfo {
                                                ip: peer_ip.to_string(),
                                                mac: mac_str,
                                                hostname: req.hostname.unwrap_or_else(|| "Android设备".into()),
                                                server_ip: server_ip.to_string(),
                                            };
                                            st_worker
                                                .lock()
                                                .unwrap_or_else(|e| e.into_inner())
                                                .leased_peers
                                                .insert(req.chaddr, peer);
                                        }
                                        let cb = ack_cb.clone();
                                        thread::spawn(move || {
                                            thread::sleep(Duration::from_millis(600));
                                            cb(server_ip, peer_ip);
                                        });
                                    }
                                }
                            }
                        });
                    }
                    Err(err) => {
                        backoff_until.insert(*ip, now + Duration::from_secs(10));
                        let hint = if err.kind() == std::io::ErrorKind::PermissionDenied
                            || err.kind() == std::io::ErrorKind::AddrInUse
                        {
                            format!(
                                "直连 DHCP 端口 67 绑定失败（可能被 Windows 网络共享 ICS 占用或需以管理员身份运行）: {}",
                                err
                            )
                        } else {
                            format!("直连 DHCP 启动失败 ({}): {}", ip, err)
                        };
                        shared_state.lock().unwrap_or_else(|e| e.into_inner()).last_error = Some(hint);
                    }
                }
            }

            // Refresh exposed active adapter list
            {
                let mut st = shared_state.lock().unwrap_or_else(|e| e.into_inner());
                let mut active: Vec<ActiveDhcpAdapter> = workers
                    .iter()
                    .map(|(ip, (name, _))| ActiveDhcpAdapter {
                        name: name.clone(),
                        ip: ip.to_string(),
                    })
                    .collect();
                active.sort_by(|a, b| a.ip.cmp(&b.ip));
                st.active_adapters = active;
                if eligible_map.is_empty() {
                    st.last_error = None;
                }
            }

            thread::sleep(Duration::from_secs(2));
        }
    });
}

#[cfg(not(windows))]
pub fn start(_on_lease_ack: Arc<dyn Fn(Ipv4Addr, Ipv4Addr) + Send + Sync>) {}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_discover(mac: [u8; 6], xid: [u8; 4]) -> Vec<u8> {
        let mut pkt = vec![0u8; 240];
        pkt[0] = 1; // BOOTREQUEST
        pkt[1] = 1; // Ethernet
        pkt[2] = 6; // HLEN
        pkt[4..8].copy_from_slice(&xid);
        pkt[28..34].copy_from_slice(&mac);
        pkt[236..240].copy_from_slice(&DHCP_MAGIC_COOKIE);
        pkt.extend_from_slice(&[53, 1, DHCP_DISCOVER]);
        pkt.extend_from_slice(&[12, 7]);
        pkt.extend_from_slice(b"Android");
        pkt.push(255);
        pkt
    }

    fn sample_request(mac: [u8; 6], xid: [u8; 4], req_ip: Ipv4Addr, server_ip: Ipv4Addr) -> Vec<u8> {
        let mut pkt = vec![0u8; 240];
        pkt[0] = 1;
        pkt[1] = 1;
        pkt[2] = 6;
        pkt[4..8].copy_from_slice(&xid);
        pkt[28..34].copy_from_slice(&mac);
        pkt[236..240].copy_from_slice(&DHCP_MAGIC_COOKIE);
        pkt.extend_from_slice(&[53, 1, DHCP_REQUEST]);
        pkt.extend_from_slice(&[50, 4]);
        pkt.extend_from_slice(&req_ip.octets());
        pkt.extend_from_slice(&[54, 4]);
        pkt.extend_from_slice(&server_ip.octets());
        pkt.push(255);
        pkt
    }

    fn extract_option(pkt: &[u8], target: u8) -> Option<Vec<u8>> {
        let mut i = 240;
        while i < pkt.len() {
            let code = pkt[i];
            i += 1;
            if code == 0 { continue; }
            if code == 255 { break; }
            if i >= pkt.len() { break; }
            let len = pkt[i] as usize;
            i += 1;
            if i + len > pkt.len() { break; }
            if code == target {
                return Some(pkt[i..i + len].to_vec());
            }
            i += len;
        }
        None
    }

    #[test]
    fn guard_only_selects_isolated_physical_ethernet_apipa_adapters() {
        let adapters = vec![
            // Eligible USB-RJ45 direct Ethernet with APIPA and no gateway
            AdapterDescriptor {
                friendly_name: "以太网 2".into(),
                description: "Realtek USB GbE Family Controller".into(),
                if_type: IF_TYPE_ETHERNET_CSMACD,
                oper_up: true,
                ipv4_addrs: vec![Ipv4Addr::new(169, 254, 66, 73)],
                has_ipv4_gateway: false,
            },
            // Office LAN Ethernet with gateway -> MUST REJECT
            AdapterDescriptor {
                friendly_name: "以太网".into(),
                description: "Intel(R) Ethernet".into(),
                if_type: IF_TYPE_ETHERNET_CSMACD,
                oper_up: true,
                ipv4_addrs: vec![Ipv4Addr::new(192, 168, 1, 50)],
                has_ipv4_gateway: true,
            },
            // APIPA with gateway -> MUST REJECT
            AdapterDescriptor {
                friendly_name: "以太网 3".into(),
                description: "USB Ethernet".into(),
                if_type: IF_TYPE_ETHERNET_CSMACD,
                oper_up: true,
                ipv4_addrs: vec![Ipv4Addr::new(169, 254, 12, 34)],
                has_ipv4_gateway: true,
            },
            // Mixed private + APIPA -> MUST REJECT
            AdapterDescriptor {
                friendly_name: "以太网 4".into(),
                description: "USB Ethernet".into(),
                if_type: IF_TYPE_ETHERNET_CSMACD,
                oper_up: true,
                ipv4_addrs: vec![Ipv4Addr::new(169, 254, 12, 35), Ipv4Addr::new(10, 0, 0, 5)],
                has_ipv4_gateway: false,
            },
            // Hyper-V vEthernet with APIPA -> MUST REJECT
            AdapterDescriptor {
                friendly_name: "vEthernet (WSL)".into(),
                description: "Hyper-V Virtual Ethernet Adapter".into(),
                if_type: IF_TYPE_ETHERNET_CSMACD,
                oper_up: true,
                ipv4_addrs: vec![Ipv4Addr::new(169, 254, 99, 1)],
                has_ipv4_gateway: false,
            },
            // Wi-Fi (IfType 71) with APIPA -> MUST REJECT
            AdapterDescriptor {
                friendly_name: "WLAN".into(),
                description: "Intel Wi-Fi 6".into(),
                if_type: 71,
                oper_up: true,
                ipv4_addrs: vec![Ipv4Addr::new(169, 254, 50, 50)],
                has_ipv4_gateway: false,
            },
        ];

        let selected = select_apipa_dhcp_adapters(&adapters);
        assert_eq!(selected, vec![("以太网 2".to_string(), Ipv4Addr::new(169, 254, 66, 73))]);
    }

    #[test]
    fn dhcp_discover_offer_request_ack_provisions_android_compatible_lease() {
        let server_ip = Ipv4Addr::new(169, 254, 66, 73);
        let mac = [0x02, 0xaa, 0xbb, 0xcc, 0xdd, 0xee];
        let xid = [0x12, 0x34, 0x56, 0x78];
        let now = Instant::now();
        let mut leases = HashMap::new();

        // 1. DISCOVER -> OFFER
        let discover = sample_discover(mac, xid);
        let offer = handle_dhcp_packet(&discover, server_ip, &mut leases, now).expect("offer");
        assert_eq!(offer.msg_type, DHCP_OFFER);
        assert!(offer.broadcast);
        assert!(offer.acked_ip.is_none());
        let offered_ip = Ipv4Addr::new(offer.bytes[16], offer.bytes[17], offer.bytes[18], offer.bytes[19]);
        assert!(is_valid_apipa_host(offered_ip));
        assert_ne!(offered_ip, server_ip);
        assert_eq!(extract_option(&offer.bytes, 1), Some(vec![255, 255, 0, 0]));
        assert_eq!(extract_option(&offer.bytes, 3), Some(server_ip.octets().to_vec()));
        assert_eq!(extract_option(&offer.bytes, 6), Some(server_ip.octets().to_vec()));
        assert_eq!(extract_option(&offer.bytes, 28), Some(vec![169, 254, 255, 255]));
        assert_eq!(extract_option(&offer.bytes, 54), Some(server_ip.octets().to_vec()));

        // 2. REQUEST -> ACK
        let request = sample_request(mac, xid, offered_ip, server_ip);
        let ack = handle_dhcp_packet(&request, server_ip, &mut leases, now).expect("ack");
        assert_eq!(ack.msg_type, DHCP_ACK);
        assert_eq!(ack.acked_ip, Some(offered_ip));
        assert_eq!(
            Ipv4Addr::new(ack.bytes[16], ack.bytes[17], ack.bytes[18], ack.bytes[19]),
            offered_ip
        );

        // 3. REQUEST for different server_id -> ignored
        let other_srv = sample_request(mac, xid, offered_ip, Ipv4Addr::new(169, 254, 1, 1));
        assert!(handle_dhcp_packet(&other_srv, server_ip, &mut leases, now).is_none());

        // 4. REQUEST for conflicting/invalid IP (outside APIPA or equal to server_ip) -> NAK
        let bad_req = sample_request(mac, xid, Ipv4Addr::new(192, 168, 1, 55), server_ip);
        let nak = handle_dhcp_packet(&bad_req, server_ip, &mut leases, now).expect("nak");
        assert_eq!(nak.msg_type, DHCP_NAK);
        assert!(nak.acked_ip.is_none());
    }

    #[test]
    fn rejects_truncated_or_malformed_dhcp_packets_safely() {
        let server_ip = Ipv4Addr::new(169, 254, 10, 1);
        let mut leases = HashMap::new();
        assert!(handle_dhcp_packet(&[], server_ip, &mut leases, Instant::now()).is_none());
        assert!(handle_dhcp_packet(&[0u8; 250], server_ip, &mut leases, Instant::now()).is_none());
        let mut truncated_opt = sample_discover([1, 2, 3, 4, 5, 6], [1, 2, 3, 4]);
        truncated_opt.truncate(241); // option 53 with missing length byte
        assert!(handle_dhcp_packet(&truncated_opt, server_ip, &mut leases, Instant::now()).is_none());
        assert_eq!(format_mac([0x02, 0xaa, 0x0b, 0xcc, 0xdd, 0x0e]), "02:aa:0b:cc:dd:0e");
    }
}

//! Windows runtime firewall inspection & one-click UAC repair for WenBox direct links.
//!
//! Design:
//! - Inspection reads Windows Defender Firewall rules directly in-process from HKLM Registry
//!   (`RegOpenKeyExW` / `RegEnumValueW`): ZERO child processes, ZERO PowerShell, ZERO AV alerts,
//!   and native UTF-16LE decoding with zero GBK/CP936 mojibake.
//! - One-click repair self-elevates `wenbox.exe --repair-firewall` via Win32 `ShellExecuteExW`
//!   (`"runas"`), and the elevated child invokes `System32\netsh.exe` directly via UTF-16 args.
use serde::Serialize;

#[cfg_attr(not(windows), allow(dead_code))]
pub const RULE_TRANSFER_HTTP: &str = "WenBox Transfer HTTP";
#[cfg_attr(not(windows), allow(dead_code))]
pub const RULE_TRANSFER_DISCOVERY: &str = "WenBox Transfer Discovery";
#[cfg_attr(not(windows), allow(dead_code))]
pub const RULE_DIRECT_DHCP: &str = "WenBox Direct DHCP";
#[cfg_attr(not(windows), allow(dead_code))]
pub const REPAIR_FIREWALL_ARG: &str = "--repair-firewall";

#[derive(Clone, Debug, Serialize, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub struct FirewallRuleStatus {
    pub supported: bool,
    pub checked: bool,
    pub http_allowed: bool,
    pub discovery_allowed: bool,
    pub dhcp_allowed: bool,
    pub needs_repair: bool,
    pub exe_path: String,
    pub detail: String,
}

impl FirewallRuleStatus {
    pub fn unsupported() -> Self {
        Self {
            supported: false,
            checked: false,
            http_allowed: true,
            discovery_allowed: true,
            dhcp_allowed: true,
            needs_repair: false,
            exe_path: String::new(),
            detail: "非 Windows 平台无需配置 Windows 防火墙".into(),
        }
    }
}

fn normalize_windows_path(path: &str) -> String {
    let trimmed = path.trim().trim_matches('"');
    let without_verbatim = trimmed.strip_prefix(r"\\?\").unwrap_or(trimmed);
    without_verbatim.replace('/', r"\").to_ascii_lowercase()
}

fn expand_basic_windows_vars(path: &str) -> String {
    let mut out = path.to_string();
    for var in ["SystemDrive", "ProgramFiles", "ProgramFiles(x86)", "SystemRoot", "LOCALAPPDATA", "USERPROFILE"] {
        if let Ok(val) = std::env::var(var) {
            let needle = format!("%{}%", var);
            if let Some(pos) = out.to_ascii_lowercase().find(&needle.to_ascii_lowercase()) {
                out.replace_range(pos..pos + needle.len(), &val);
            }
        }
    }
    out
}

fn profile_tokens_cover_public(profiles: &[&str]) -> bool {
    // In Windows Firewall Registry syntax, omitting `Profile=` means ALL profiles (Domain+Private+Public).
    if profiles.is_empty() {
        return true;
    }
    profiles.iter().any(|raw| {
        let lower = raw.trim().to_ascii_lowercase();
        lower == "any"
            || lower == "all"
            || lower.contains("public")
            || lower == "0"
            || lower.parse::<u64>().map(|m| m == 0 || (m & 4) != 0).unwrap_or(false)
    })
}

fn protocol_matches_value(protocol: Option<&str>, expected_num: &str, expected_name: &str) -> bool {
    match protocol {
        None => true, // Omitted Protocol= applies to all protocols
        Some(raw) => {
            let trimmed = raw.trim();
            trimmed.eq_ignore_ascii_case("any")
                || trimmed == "256"
                || trimmed == expected_num
                || trimmed.eq_ignore_ascii_case(expected_name)
        }
    }
}

fn port_list_matches(lports: &[&str], expected_port: u16) -> bool {
    // Omitted LPort= applies to all local ports (e.g. app-wide allow rules created by Defender popup).
    if lports.is_empty() {
        return true;
    }
    let port_str = expected_port.to_string();
    lports.iter().any(|raw| {
        let trimmed = raw.trim();
        if trimmed.is_empty() || trimmed.eq_ignore_ascii_case("any") || trimmed == "*" {
            return true;
        }
        trimmed.split(',').any(|item| {
            let item = item.trim();
            if item == port_str {
                return true;
            }
            if let Some((start, end)) = item.split_once('-') {
                if let (Ok(a), Ok(b)) = (start.trim().parse::<u16>(), end.trim().parse::<u16>()) {
                    return expected_port >= a && expected_port <= b;
                }
            }
            false
        })
    })
}

/// Evaluate Windows Firewall rule strings read from:
/// `HKLM\SYSTEM\CurrentControlSet\Services\SharedAccess\Parameters\FirewallPolicy\FirewallRules`
/// Example format:
/// `v2.31|Action=Allow|Active=TRUE|Dir=In|Protocol=6|LPort=9527|App=C:\WenBox\wenbox.exe|Name=WenBox Transfer HTTP|`
pub fn evaluate_registry_rules(rules: &[String], exe_path: &str) -> FirewallRuleStatus {
    let target_exe = normalize_windows_path(exe_path);
    let mut http_allowed = false;
    let mut discovery_allowed = false;
    let mut dhcp_allowed = false;

    for rule in rules {
        let mut action: Option<&str> = None;
        let mut active: Option<&str> = None;
        let mut dir: Option<&str> = None;
        let mut protocol: Option<&str> = None;
        let mut app: Option<&str> = None;
        let mut profiles: Vec<&str> = Vec::new();
        let mut lports: Vec<&str> = Vec::new();

        for part in rule.split('|') {
            let Some((key, val)) = part.split_once('=') else {
                continue;
            };
            match key.trim() {
                k if k.eq_ignore_ascii_case("Action") => action = Some(val.trim()),
                k if k.eq_ignore_ascii_case("Active") => active = Some(val.trim()),
                k if k.eq_ignore_ascii_case("Dir") => dir = Some(val.trim()),
                k if k.eq_ignore_ascii_case("Profile") => profiles.push(val.trim()),
                k if k.eq_ignore_ascii_case("Protocol") => protocol = Some(val.trim()),
                k if k.eq_ignore_ascii_case("LPort") => lports.push(val.trim()),
                k if k.eq_ignore_ascii_case("App") => app = Some(val.trim()),
                _ => {}
            }
        }

        if !action.is_some_and(|v| v.eq_ignore_ascii_case("Allow")) {
            continue;
        }
        if !active.is_some_and(|v| v.eq_ignore_ascii_case("TRUE")) {
            continue;
        }
        if !dir.is_some_and(|v| v.eq_ignore_ascii_case("In")) {
            continue;
        }
        if !profile_tokens_cover_public(&profiles) {
            continue;
        }

        // Match either our exact executable path OR port-only rule (no App= specified) with explicit port.
        let app_matched = match app {
            Some(a) if !a.is_empty() && !a.eq_ignore_ascii_case("any") => {
                if target_exe.is_empty() {
                    true
                } else {
                    let expanded = expand_basic_windows_vars(a);
                    normalize_windows_path(&expanded) == target_exe
                }
            }
            _ => !lports.is_empty(), // Avoid treating a global allow-all rule without App & LPort as valid
        };
        if !app_matched {
            continue;
        }

        if protocol_matches_value(protocol, "6", "TCP") && port_list_matches(&lports, 9527) {
            http_allowed = true;
        }
        if protocol_matches_value(protocol, "17", "UDP") && port_list_matches(&lports, 9528) {
            discovery_allowed = true;
        }
        if protocol_matches_value(protocol, "17", "UDP") && port_list_matches(&lports, 67) {
            dhcp_allowed = true;
        }
    }

    let needs_repair = !http_allowed || !discovery_allowed;
    let detail = if !needs_repair && dhcp_allowed {
        "公用网络入站规则已放行（TCP 9527 / UDP 9528 / UDP 67）".into()
    } else if !needs_repair {
        "公用网络快传规则已放行（TCP 9527 / UDP 9528），直连自动分址 UDP 67 尚未放行".into()
    } else {
        let mut missing = Vec::new();
        if !http_allowed {
            missing.push("TCP 9527");
        }
        if !discovery_allowed {
            missing.push("UDP 9528");
        }
        format!(
            "Windows 公用网络防火墙缺少入站放行规则（{}），网线直连时可能拦截手机加入或互发现",
            missing.join(" / ")
        )
    };

    FirewallRuleStatus {
        supported: true,
        checked: true,
        http_allowed,
        discovery_allowed,
        dhcp_allowed,
        needs_repair,
        exe_path: exe_path.to_string(),
        detail,
    }
}

#[cfg(windows)]
fn to_wide_null(s: &str) -> Vec<u16> {
    s.encode_utf16().chain(std::iter::once(0)).collect()
}

#[cfg(windows)]
fn current_exe_clean() -> String {
    std::env::current_exe()
        .ok()
        .map(|p| {
            let s = p.to_string_lossy().into_owned();
            s.strip_prefix(r"\\?\").unwrap_or(&s).to_string()
        })
        .unwrap_or_default()
}

#[cfg(windows)]
fn read_registry_firewall_rules(subkey: &str) -> Vec<String> {
    use std::ptr;
    use windows_sys::Win32::Foundation::{ERROR_MORE_DATA, ERROR_NO_MORE_ITEMS, ERROR_SUCCESS};
    use windows_sys::Win32::System::Registry::{
        RegCloseKey, RegEnumValueW, RegOpenKeyExW, HKEY, HKEY_LOCAL_MACHINE, KEY_READ,
        REG_EXPAND_SZ, REG_SZ,
    };

    let subkey_w = to_wide_null(subkey);
    let mut hkey: HKEY = ptr::null_mut();
    // SAFETY: valid NUL-terminated UTF-16 subkey path and output HKEY pointer.
    let rc = unsafe { RegOpenKeyExW(HKEY_LOCAL_MACHINE, subkey_w.as_ptr(), 0, KEY_READ, &mut hkey) };
    if rc != ERROR_SUCCESS || hkey.is_null() {
        return Vec::new();
    }

    let mut rules = Vec::new();
    let mut index: u32 = 0;
    let mut name_buf = vec![0u16; 512];
    let mut data_buf = vec![0u8; 4096];

    loop {
        let mut name_len = name_buf.len() as u32;
        let mut data_len = data_buf.len() as u32;
        let mut value_type: u32 = 0;
        // SAFETY: buffers are writable with exact capacities passed to RegEnumValueW.
        let status = unsafe {
            RegEnumValueW(
                hkey,
                index,
                name_buf.as_mut_ptr(),
                &mut name_len,
                ptr::null(),
                &mut value_type,
                data_buf.as_mut_ptr(),
                &mut data_len,
            )
        };
        if status == ERROR_NO_MORE_ITEMS {
            break;
        }
        if status == ERROR_MORE_DATA {
            if (data_len as usize) > data_buf.len() && (data_len as usize) <= 65536 {
                data_buf.resize(data_len as usize, 0);
                continue;
            }
            if name_buf.len() < 4096 {
                name_buf.resize(name_buf.len() * 2, 0);
                continue;
            }
            index += 1;
            continue;
        }
        if status != ERROR_SUCCESS {
            break;
        }
        index += 1;

        if value_type == REG_SZ || value_type == REG_EXPAND_SZ {
            let byte_len = (data_len as usize).min(data_buf.len());
            let word_len = byte_len / 2;
            let mut words = Vec::with_capacity(word_len);
            for chunk in data_buf[..word_len * 2].chunks_exact(2) {
                let unit = u16::from_le_bytes([chunk[0], chunk[1]]);
                if unit == 0 {
                    break;
                }
                words.push(unit);
            }
            if !words.is_empty() {
                rules.push(String::from_utf16_lossy(&words));
            }
        }
    }

    // SAFETY: hkey was successfully opened by RegOpenKeyExW above.
    unsafe { RegCloseKey(hkey) };
    rules
}

#[cfg(windows)]
pub fn check_status() -> FirewallRuleStatus {
    let exe_path = current_exe_clean();
    let mut rules = read_registry_firewall_rules(
        r"SYSTEM\CurrentControlSet\Services\SharedAccess\Parameters\FirewallPolicy\FirewallRules",
    );
    rules.extend(read_registry_firewall_rules(
        r"SOFTWARE\Policies\Microsoft\WindowsFirewall\FirewallRules",
    ));
    evaluate_registry_rules(&rules, &exe_path)
}

#[cfg(not(windows))]
pub fn check_status() -> FirewallRuleStatus {
    FirewallRuleStatus::unsupported()
}

/// Runs inside the UAC-elevated child (`wenbox.exe --repair-firewall`).
/// Calls `System32\netsh.exe` directly via UTF-16 `CreateProcessW` (no PowerShell, no cmd.exe).
#[cfg(windows)]
pub fn run_elevated_repair_cli() -> i32 {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x08000000;

    let exe_path = current_exe_clean();
    if exe_path.is_empty() {
        return 1;
    }
    let windir = std::env::var("WINDIR").unwrap_or_else(|_| r"C:\Windows".into());
    let netsh = format!(r"{}\System32\netsh.exe", windir.trim_end_matches('\\'));
    let program_arg = format!("program={}", exe_path);

    for name in [RULE_TRANSFER_HTTP, RULE_TRANSFER_DISCOVERY, RULE_DIRECT_DHCP] {
        let _ = std::process::Command::new(&netsh)
            .args(["advfirewall", "firewall", "delete", "rule", &format!("name={}", name)])
            .creation_flags(CREATE_NO_WINDOW)
            .status();
    }

    let add_commands: [Vec<String>; 3] = [
        vec![
            "advfirewall".into(), "firewall".into(), "add".into(), "rule".into(),
            format!("name={}", RULE_TRANSFER_HTTP),
            "dir=in".into(), "action=allow".into(), "protocol=TCP".into(),
            "localport=9527".into(), "remoteip=LocalSubnet".into(), "profile=any".into(),
            program_arg.clone(),
        ],
        vec![
            "advfirewall".into(), "firewall".into(), "add".into(), "rule".into(),
            format!("name={}", RULE_TRANSFER_DISCOVERY),
            "dir=in".into(), "action=allow".into(), "protocol=UDP".into(),
            "localport=9528".into(), "remoteip=LocalSubnet".into(), "profile=any".into(),
            program_arg.clone(),
        ],
        vec![
            "advfirewall".into(), "firewall".into(), "add".into(), "rule".into(),
            format!("name={}", RULE_DIRECT_DHCP),
            "dir=in".into(), "action=allow".into(), "protocol=UDP".into(),
            "localport=67".into(), "profile=any".into(),
            program_arg,
        ],
    ];

    for args in &add_commands {
        let ok = std::process::Command::new(&netsh)
            .args(args)
            .creation_flags(CREATE_NO_WINDOW)
            .status()
            .map(|s| s.success())
            .unwrap_or(false);
        if !ok {
            return 2;
        }
    }
    0
}

#[cfg(windows)]
pub fn repair_firewall() -> Result<FirewallRuleStatus, String> {
    use std::mem;
    use windows_sys::Win32::Foundation::CloseHandle;
    use windows_sys::Win32::System::Threading::{GetExitCodeProcess, WaitForSingleObject};
    use windows_sys::Win32::UI::Shell::{ShellExecuteExW, SEE_MASK_NOCLOSEPROCESS, SHELLEXECUTEINFOW};

    let exe_path = current_exe_clean();
    if exe_path.is_empty() {
        return Err("无法获取当前程序路径".into());
    }
    let verb = to_wide_null("runas");
    let file = to_wide_null(&exe_path);
    let params = to_wide_null(REPAIR_FIREWALL_ARG);

    // SAFETY: SHELLEXECUTEINFOW is a POD C struct; zero-init + cbSize + valid UTF-16 pointers.
    let mut info: SHELLEXECUTEINFOW = unsafe { mem::zeroed() };
    info.cbSize = mem::size_of::<SHELLEXECUTEINFOW>() as u32;
    info.fMask = SEE_MASK_NOCLOSEPROCESS;
    info.lpVerb = verb.as_ptr();
    info.lpFile = file.as_ptr();
    info.lpParameters = params.as_ptr();
    info.nShow = 0; // SW_HIDE

    let ok = unsafe { ShellExecuteExW(&mut info) };
    if ok == 0 {
        return Err("已取消管理员授权，未能修改 Windows 防火墙规则".into());
    }

    let mut exit_code: u32 = 1;
    if !info.hProcess.is_null() {
        unsafe {
            WaitForSingleObject(info.hProcess, 60_000);
            GetExitCodeProcess(info.hProcess, &mut exit_code);
            CloseHandle(info.hProcess);
        }
    }
    if exit_code != 0 {
        return Err(format!("写入防火墙规则失败（退出码 {}）", exit_code));
    }
    Ok(check_status())
}

#[cfg(not(windows))]
pub fn repair_firewall() -> Result<FirewallRuleStatus, String> {
    Ok(FirewallRuleStatus::unsupported())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn evaluates_registry_rules_for_public_profile_and_missing_ports() {
        let exe = r"C:\Program Files\WenBox\wenbox.exe";
        let only_private = vec![
            r"v2.31|Action=Allow|Active=TRUE|Dir=In|Profile=Private|Protocol=6|LPort=9527|App=C:\Program Files\WenBox\wenbox.exe|Name=WenBox|".to_string(),
            r"v2.31|Action=Allow|Active=TRUE|Dir=In|Profile=Private|Protocol=17|LPort=9528|App=C:\Program Files\WenBox\wenbox.exe|Name=WenBox|".to_string(),
        ];
        let status = evaluate_registry_rules(&only_private, exe);
        assert!(status.checked);
        assert!(!status.http_allowed);
        assert!(!status.discovery_allowed);
        assert!(status.needs_repair);

        // Omitted Profile= means ALL profiles (netsh profile=any); repeated Profile=Private|Profile=Public also covers Public.
        let all_allowed = vec![
            r"v2.31|Action=Allow|Active=TRUE|Dir=In|Protocol=6|LPort=9527|App=c:\program files\wenbox\wenbox.exe|Name=WenBox Transfer HTTP|".to_string(),
            r"v2.31|Action=Allow|Active=TRUE|Dir=In|Profile=Private|Profile=Public|Protocol=17|LPort=9528|App=C:\Program Files\WenBox\wenbox.exe|Name=WenBox Transfer Discovery|".to_string(),
            r"v2.31|Action=Allow|Active=TRUE|Dir=In|Protocol=17|LPort=67|App=C:\Program Files\WenBox\wenbox.exe|Name=WenBox Direct DHCP|".to_string(),
        ];
        let ok = evaluate_registry_rules(&all_allowed, exe);
        assert!(ok.http_allowed);
        assert!(ok.discovery_allowed);
        assert!(ok.dhcp_allowed);
        assert!(!ok.needs_repair);
    }

    #[test]
    fn recognizes_defender_popup_app_wide_allow_rules_and_rejects_disabled_or_other_exe() {
        let exe = r"\\?\D:\Tools\WenBox\wenbox.exe";
        let rules = vec![
            // Disabled rule must be ignored
            r"v2.31|Action=Allow|Active=FALSE|Dir=In|Profile=Public|Protocol=6|LPort=9527|App=D:\Tools\WenBox\wenbox.exe|Name=Disabled|".to_string(),
            // Wrong executable must be ignored
            r"v2.31|Action=Allow|Active=TRUE|Dir=In|Profile=Public|Protocol=6|LPort=9527|App=C:\Other\wenbox.exe|Name=Other|".to_string(),
            // Windows Defender popup app-wide rule (no LPort= and no Protocol=)
            r"v2.31|Action=Allow|Active=TRUE|Dir=In|Profile=Public|App=D:\Tools\WenBox\wenbox.exe|Name=wenbox.exe|".to_string(),
        ];
        let status = evaluate_registry_rules(&rules, exe);
        assert!(status.http_allowed);
        assert!(status.discovery_allowed);
        assert!(status.dhcp_allowed);
        assert!(!status.needs_repair);

        // Outbound or Block rules must never satisfy inbound allow checks
        let block_and_out = vec![
            r"v2.31|Action=Block|Active=TRUE|Dir=In|Profile=Public|App=D:\Tools\WenBox\wenbox.exe|Name=Block|".to_string(),
            r"v2.31|Action=Allow|Active=TRUE|Dir=Out|Profile=Public|App=D:\Tools\WenBox\wenbox.exe|Name=Out|".to_string(),
        ];
        let blocked = evaluate_registry_rules(&block_and_out, exe);
        assert!(!blocked.http_allowed);
        assert!(!blocked.discovery_allowed);
        assert!(blocked.needs_repair);
    }
}

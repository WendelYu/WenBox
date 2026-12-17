//! Windows runtime firewall inspection & one-click UAC repair for WenBox direct links.
//! Covers both installed builds and portable (`wenbox.exe`) runs where NSIS rules were not applied.
use base64::Engine;
use serde::Serialize;

pub const RULE_TRANSFER_HTTP: &str = "WenBox Transfer HTTP";
pub const RULE_TRANSFER_DISCOVERY: &str = "WenBox Transfer Discovery";
pub const RULE_DIRECT_DHCP: &str = "WenBox Direct DHCP";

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

fn profile_covers_public(profile: &serde_json::Value) -> bool {
    match profile {
        serde_json::Value::Number(num) => {
            // NetFirewallRule Profile enum: Any = 0, Domain = 1, Private = 2, Public = 4.
            match num.as_u64() {
                Some(0) => true,
                Some(mask) => (mask & 4) != 0,
                None => false,
            }
        }
        serde_json::Value::String(s) => {
            let lower = s.to_ascii_lowercase();
            lower == "any"
                || lower.contains("public")
                || lower.contains("公用")
                || lower == "0"
                || lower.parse::<u64>().map(|m| m == 0 || (m & 4) != 0).unwrap_or(false)
        }
        _ => false,
    }
}

fn protocol_matches(value: &serde_json::Value, expected: &str) -> bool {
    let Some(s) = value.as_str() else {
        return false;
    };
    let lower = s.trim().to_ascii_lowercase();
    lower == "any" || lower.eq_ignore_ascii_case(expected)
}

fn port_matches(value: &serde_json::Value, expected_port: u16) -> bool {
    let port_str = expected_port.to_string();
    match value {
        serde_json::Value::String(s) => {
            let trimmed = s.trim();
            if trimmed.eq_ignore_ascii_case("any") {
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
        }
        serde_json::Value::Array(arr) => arr.iter().any(|v| port_matches(v, expected_port)),
        serde_json::Value::Number(n) => n.as_u64() == Some(u64::from(expected_port)),
        _ => false,
    }
}

fn program_matches(value: &serde_json::Value, exe_path: &str) -> bool {
    let Some(raw) = value.as_str() else {
        return true;
    };
    let trimmed = raw.trim();
    if trimmed.is_empty() || trimmed.eq_ignore_ascii_case("any") {
        return true;
    }
    if exe_path.is_empty() {
        return true;
    }
    normalize_windows_path(trimmed) == normalize_windows_path(exe_path)
}

/// Evaluate the JSON emitted by PowerShell's `Get-NetFirewallRule` query.
pub fn evaluate_rules_json(json: &str, exe_path: &str) -> FirewallRuleStatus {
    let trimmed = json.trim();
    let entries: Vec<serde_json::Value> = if trimmed.is_empty() {
        Vec::new()
    } else {
        match serde_json::from_str::<serde_json::Value>(trimmed) {
            Ok(serde_json::Value::Array(arr)) => arr,
            Ok(obj @ serde_json::Value::Object(_)) => vec![obj],
            _ => {
                return FirewallRuleStatus {
                    supported: true,
                    checked: false,
                    http_allowed: false,
                    discovery_allowed: false,
                    dhcp_allowed: false,
                    needs_repair: true,
                    exe_path: exe_path.to_string(),
                    detail: "无法解析 Windows 防火墙规则输出".into(),
                };
            }
        }
    };

    let mut http_allowed = false;
    let mut discovery_allowed = false;
    let mut dhcp_allowed = false;

    for item in entries {
        if !profile_covers_public(&item["profile"]) {
            continue;
        }
        if !program_matches(&item["program"], exe_path) {
            continue;
        }
        if protocol_matches(&item["protocol"], "TCP") && port_matches(&item["port"], 9527) {
            http_allowed = true;
        }
        if protocol_matches(&item["protocol"], "UDP") && port_matches(&item["port"], 9528) {
            discovery_allowed = true;
        }
        if protocol_matches(&item["protocol"], "UDP") && port_matches(&item["port"], 67) {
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
            "Windows 公用网络防火墙缺少入站放行规则（{}），可能导致网线直连时手机无法加入或无法互发现",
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

pub fn build_repair_script(exe_path: &str) -> Result<String, String> {
    let clean = exe_path.trim().trim_matches('"');
    let clean = clean.strip_prefix(r"\\?\").unwrap_or(clean);
    if clean.is_empty() || clean.chars().any(|c| c.is_control()) {
        return Err("无效的可执行文件路径".into());
    }
    let ps_escaped = clean.replace('\'', "''");
    Ok(format!(
        "$ErrorActionPreference = 'Stop'\n\
         $exe = '{exe}'\n\
         $netsh = Join-Path $env:WINDIR 'System32\\netsh.exe'\n\
         & $netsh advfirewall firewall delete rule name='{http}' | Out-Null\n\
         & $netsh advfirewall firewall delete rule name='{disc}' | Out-Null\n\
         & $netsh advfirewall firewall delete rule name='{dhcp}' | Out-Null\n\
         & $netsh advfirewall firewall add rule name='{http}' dir=in action=allow protocol=TCP localport=9527 remoteip=LocalSubnet profile=any (\"program=\" + $exe) | Out-Null\n\
         if ($LASTEXITCODE -ne 0) {{ exit $LASTEXITCODE }}\n\
         & $netsh advfirewall firewall add rule name='{disc}' dir=in action=allow protocol=UDP localport=9528 remoteip=LocalSubnet profile=any (\"program=\" + $exe) | Out-Null\n\
         if ($LASTEXITCODE -ne 0) {{ exit $LASTEXITCODE }}\n\
         & $netsh advfirewall firewall add rule name='{dhcp}' dir=in action=allow protocol=UDP localport=67 profile=any (\"program=\" + $exe) | Out-Null\n\
         if ($LASTEXITCODE -ne 0) {{ exit $LASTEXITCODE }}\n",
        exe = ps_escaped,
        http = RULE_TRANSFER_HTTP,
        disc = RULE_TRANSFER_DISCOVERY,
        dhcp = RULE_DIRECT_DHCP
    ))
}

pub fn encode_powershell_utf16le(script: &str) -> String {
    let mut bytes = Vec::with_capacity(script.len() * 2);
    for unit in script.encode_utf16() {
        bytes.extend_from_slice(&unit.to_le_bytes());
    }
    base64::engine::general_purpose::STANDARD.encode(bytes)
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
pub fn check_status() -> FirewallRuleStatus {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x08000000;
    let exe_path = current_exe_clean();
    let ps_exe = exe_path.replace('\'', "''");
    let query_script = format!(
        "$ErrorActionPreference='SilentlyContinue'\n\
         $target='{exe}'.ToLowerInvariant()\n\
         $names=@('{http}','{disc}','{dhcp}')\n\
         $out=@()\n\
         $rules=Get-NetFirewallRule -Direction Inbound -Action Allow -Enabled True\n\
         foreach($r in $rules){{\n\
           $app=($r | Get-NetFirewallApplicationFilter | Select-Object -First 1).Program\n\
           $matchName=$names -contains $r.DisplayName\n\
           $matchExe=$app -and ($app.Trim('\"').ToLowerInvariant() -eq $target)\n\
           if(-not $matchName -and -not $matchExe){{ continue }}\n\
           $pf=$r | Get-NetFirewallPortFilter | Select-Object -First 1\n\
           $out += [pscustomobject]@{{ name=$r.DisplayName; profile=[string]$r.Profile; protocol=[string]$pf.Protocol; port=$pf.LocalPort; program=[string]$app }}\n\
         }}\n\
         if($out.Count -eq 0){{ '[]' }} else {{ $out | ConvertTo-Json -Compress -Depth 3 }}\n",
        exe = ps_exe,
        http = RULE_TRANSFER_HTTP,
        disc = RULE_TRANSFER_DISCOVERY,
        dhcp = RULE_DIRECT_DHCP
    );
    let encoded = encode_powershell_utf16le(&query_script);
    let output = std::process::Command::new("powershell.exe")
        .args(["-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-EncodedCommand", &encoded])
        .creation_flags(CREATE_NO_WINDOW)
        .output();
    match output {
        Ok(out) if out.status.success() => {
            let stdout = String::from_utf8_lossy(&out.stdout);
            evaluate_rules_json(&stdout, &exe_path)
        }
        Ok(out) => FirewallRuleStatus {
            supported: true,
            checked: false,
            http_allowed: false,
            discovery_allowed: false,
            dhcp_allowed: false,
            needs_repair: true,
            exe_path,
            detail: format!("查询防火墙规则失败: {}", String::from_utf8_lossy(&out.stderr).trim()),
        },
        Err(err) => FirewallRuleStatus {
            supported: true,
            checked: false,
            http_allowed: false,
            discovery_allowed: false,
            dhcp_allowed: false,
            needs_repair: true,
            exe_path,
            detail: format!("无法启动 PowerShell 查询防火墙状态: {}", err),
        },
    }
}

#[cfg(not(windows))]
pub fn check_status() -> FirewallRuleStatus {
    FirewallRuleStatus::unsupported()
}

#[cfg(windows)]
pub fn repair_firewall() -> Result<FirewallRuleStatus, String> {
    use std::os::windows::process::CommandExt;
    const CREATE_NO_WINDOW: u32 = 0x08000000;
    let exe_path = current_exe_clean();
    let repair_script = build_repair_script(&exe_path)?;
    let encoded_inner = encode_powershell_utf16le(&repair_script);
    let launcher = format!(
        "$p = Start-Process -FilePath (Join-Path $env:WINDIR 'System32\\WindowsPowerShell\\v1.0\\powershell.exe') \
         -ArgumentList @('-NoProfile','-NonInteractive','-WindowStyle','Hidden','-EncodedCommand','{inner}') \
         -Verb RunAs -Wait -PassThru -WindowStyle Hidden\n\
         if ($null -eq $p) {{ exit 1 }}\n\
         exit $p.ExitCode\n",
        inner = encoded_inner
    );
    let encoded_outer = encode_powershell_utf16le(&launcher);
    let output = std::process::Command::new("powershell.exe")
        .args(["-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-EncodedCommand", &encoded_outer])
        .creation_flags(CREATE_NO_WINDOW)
        .output()
        .map_err(|e| format!("无法拉起管理员授权添加防火墙规则: {}", e))?;
    if !output.status.success() {
        let stderr = String::from_utf8_lossy(&output.stderr).trim().to_string();
        return Err(if stderr.is_empty() {
            "用户取消了管理员授权，或防火墙规则写入失败".into()
        } else {
            format!("防火墙规则配置失败: {}", stderr)
        });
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
    fn evaluates_public_rules_and_detects_missing_ports() {
        let exe = r"C:\Program Files\WenBox\wenbox.exe";
        let only_private = r#"[
            {"name":"WenBox","profile":"Private","protocol":"TCP","port":"9527","program":"C:\\Program Files\\WenBox\\wenbox.exe"},
            {"name":"WenBox","profile":"Private","protocol":"UDP","port":"9528","program":"C:\\Program Files\\WenBox\\wenbox.exe"}
        ]"#;
        let status = evaluate_rules_json(only_private, exe);
        assert!(status.checked);
        assert!(!status.http_allowed);
        assert!(!status.discovery_allowed);
        assert!(status.needs_repair);

        let all_allowed = r#"[
            {"name":"WenBox Transfer HTTP","profile":"Any","protocol":"TCP","port":"9527","program":"c:\\program files\\wenbox\\wenbox.exe"},
            {"name":"WenBox Transfer Discovery","profile":"Public, Private","protocol":"UDP","port":"9528","program":"C:\\Program Files\\WenBox\\wenbox.exe"},
            {"name":"WenBox Direct DHCP","profile":4,"protocol":"UDP","port":"67","program":"C:\\Program Files\\WenBox\\wenbox.exe"}
        ]"#;
        let ok = evaluate_rules_json(all_allowed, exe);
        assert!(ok.http_allowed);
        assert!(ok.discovery_allowed);
        assert!(ok.dhcp_allowed);
        assert!(!ok.needs_repair);
    }

    #[test]
    fn handles_powershell_single_object_json_and_wrong_program_path() {
        let single = r#"{"name":"WenBox Transfer HTTP","profile":"Any","protocol":"TCP","port":"9527","program":"D:\\Other\\wenbox.exe"}"#;
        let wrong = evaluate_rules_json(single, r"C:\WenBox\wenbox.exe");
        assert!(!wrong.http_allowed);
        assert!(wrong.needs_repair);

        let right = evaluate_rules_json(single, r"\\?\D:\Other\wenbox.exe");
        assert!(right.http_allowed);
        assert!(!right.discovery_allowed);
        assert!(right.needs_repair);
    }

    #[test]
    fn builds_safe_repair_script_and_utf16le_base64() {
        let script = build_repair_script(r"\\?\C:\Users\O'Neil\WenBox\wenbox.exe").unwrap();
        assert!(script.contains(r"C:\Users\O''Neil\WenBox\wenbox.exe"));
        assert!(script.contains("localport=9527"));
        assert!(script.contains("localport=9528"));
        assert!(script.contains("localport=67"));
        assert!(script.contains("profile=any"));

        let encoded = encode_powershell_utf16le("hi");
        assert_eq!(encoded, "aABpAA==");
        assert!(build_repair_script("C:\\bad\npath\\wenbox.exe").is_err());
    }
}

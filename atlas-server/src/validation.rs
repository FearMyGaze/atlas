use std::net::{IpAddr, Ipv4Addr, Ipv6Addr};

pub const MAX_EMAIL_LEN: usize = 254;
pub const MAX_PASSWORD_LEN: usize = 72;
pub const MIN_PASSWORD_LEN: usize = 8;
pub const MAX_NAME_LEN: usize = 255;
pub const MAX_MIME_LEN: usize = 100;
pub const MIN_PASSPHRASE_LEN: usize = 12;
pub const MAX_PASSPHRASE_LEN: usize = 128;
pub const MAX_DOWNLOAD_FORMAT_LEN: usize = 256;
pub const MAX_ACTIVE_UPLOADS_PER_USER: usize = 16;
pub const MAX_PENDING_SESSIONS_PER_USER: usize = 10;

pub const KNOWN_MIMES: &[&str] = &[
    "text/plain",
    "application/octet-stream",
    "application/pdf",
    "image/jpeg",
    "image/png",
    "image/webp",
    "image/gif",
    "image/bmp",
    "image/tiff",
    "video/mp4",
    "video/webm",
    "video/ogg",
    "video/quicktime",
    "video/x-matroska",
    "video/avi",
    "audio/mpeg",
    "audio/mp3",
    "audio/wav",
    "audio/ogg",
    "audio/flac",
    "audio/aac",
    "audio/m4a",
];

pub fn validate_mime(mime: &str) -> bool {
    KNOWN_MIMES.contains(&mime)
}

/// Returns the canonical storage file type expected for a MIME type.
pub fn expected_file_type(mime: &str) -> &'static str {
    if mime == "application/octet-stream" {
        return "other";
    }
    if mime.starts_with("video/") {
        "video"
    } else if mime.starts_with("audio/") {
        "audio"
    } else if mime.starts_with("image/") {
        "image"
    } else {
        "document"
    }
}

/// Validates that `file_type` is one of the known storage subdirectories and
/// is consistent with `mime`.
pub fn validate_file_type(mime: &str, file_type: &str) -> bool {
    let expected = expected_file_type(mime);
    match expected {
        "document" => matches!(file_type, "document" | "application"),
        "other" => matches!(file_type, "other" | "document" | "application"),
        other => file_type == other,
    }
}

/// Safely validates an opaque identifier used in filesystem paths or filters.
pub fn is_safe_id(value: &str) -> bool {
    !value.is_empty()
        && value.len() <= 128
        && value
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

/// Share tokens are 64 hex characters; accept a small compatible range.
pub fn is_valid_share_token(value: &str) -> bool {
    (16..=128).contains(&value.len()) && value.bytes().all(|b| b.is_ascii_alphanumeric())
}

/// Rejects control characters and overlong display filenames.
pub fn validate_file_name(name: &str) -> bool {
    name.len() <= MAX_NAME_LEN && !name.chars().any(|c| c.is_control())
}

/// Validates a user-supplied download passphrase if one is provided.
pub fn validate_passphrase(passphrase: &str) -> bool {
    passphrase.len() >= MIN_PASSPHRASE_LEN && passphrase.len() <= MAX_PASSPHRASE_LEN
}

/// Restricts yt-dlp format selectors to a conservative allowlist charset.
pub fn validate_download_format(format: &str) -> bool {
    !format.is_empty()
        && format.len() <= MAX_DOWNLOAD_FORMAT_LEN
        && !format.starts_with('-')
        && format.bytes().all(|b| {
            b.is_ascii_alphanumeric()
                || matches!(
                    b,
                    b'_' | b'-'
                        | b'+'
                        | b'*'
                        | b'/'
                        | b'.'
                        | b'['
                        | b']'
                        | b'('
                        | b')'
                        | b'<'
                        | b'>'
                        | b'='
                        | b'!'
                        | b':'
                        | b','
                        | b' '
                        | b'?'
                )
        })
}

/// Returns true when an IP address belongs to a local/private range that must
/// not be reachable through server-side URL downloads (SSRF protection).
pub fn is_blocked_ip(ip: IpAddr) -> bool {
    match ip {
        IpAddr::V4(v4) => is_blocked_ipv4(v4),
        IpAddr::V6(v6) => {
            if let Some(mapped) = v6.to_ipv4_mapped() {
                return is_blocked_ipv4(mapped);
            }
            is_blocked_ipv6(v6)
        }
    }
}

fn is_blocked_ipv4(ip: Ipv4Addr) -> bool {
    let octets = ip.octets();
    ip.is_unspecified()
        || ip.is_loopback()
        || ip.is_private()
        || ip.is_link_local()
        || ip.is_broadcast()
        || ip.is_multicast()
        || ip.is_documentation()
        // Carrier-grade NAT 100.64.0.0/10
        || (octets[0] == 100 && (octets[1] & 0xc0) == 64)
        // Reserved / benchmark / 0.0.0.0/8
        || octets[0] == 0
        || (octets[0] == 192 && octets[1] == 0 && octets[2] == 0)
        || (octets[0] == 198 && (octets[1] == 18 || octets[1] == 19))
}

fn is_blocked_ipv6(ip: Ipv6Addr) -> bool {
    let segments = ip.segments();
    ip.is_unspecified()
        || ip.is_loopback()
        || ip.is_multicast()
        || segments[..6] == [0; 6] // deprecated IPv4-compatible ::/96
        || ((segments[0] & 0xfe00) == 0xfc00) // unique local fc00::/7
        || ((segments[0] & 0xffc0) == 0xfe80) // link local fe80::/10
        || ((segments[0] & 0xffc0) == 0xfec0) // site local (deprecated)
        || (segments[0] == 0x2001 && segments[1] == 0x0db8) // documentation 2001:db8::/32
        || (segments[0] == 0x0064 && segments[1] == 0xff9b) // NAT64 64:ff9b::/32
}

fn is_blocked_hostname(host: &str) -> bool {
    let host = host.trim_end_matches('.').to_ascii_lowercase();
    host == "localhost"
        || host.ends_with(".localhost")
        || host.ends_with(".local")
        || host.ends_with(".internal")
        || host.ends_with(".home.arpa")
        || host == "metadata"
        || host == "instance-data"
}

fn strip_ipv6_brackets(host: &str) -> &str {
    host.strip_prefix('[')
        .and_then(|h| h.strip_suffix(']'))
        .unwrap_or(host)
}

/// Validates a download URL syntactically and blocks obvious local targets.
/// DNS resolution checks are done separately by the async caller.
pub fn validate_download_url_syntax(raw: &str) -> Result<reqwest::Url, &'static str> {
    if raw.len() > 2048 || raw.chars().any(|c| c.is_control()) {
        return Err("invalid url");
    }
    let url = reqwest::Url::parse(raw).map_err(|_| "invalid url")?;
    match url.scheme() {
        "http" | "https" => {}
        _ => return Err("unsupported url scheme"),
    }
    if !url.username().is_empty() || url.password().is_some() {
        return Err("url credentials are not allowed");
    }
    let host = url.host_str().ok_or("missing url host")?;
    let host = strip_ipv6_brackets(host);
    if let Ok(ip) = host.parse::<IpAddr>() {
        if is_blocked_ip(ip) {
            return Err("private url targets are not allowed");
        }
    } else if is_blocked_hostname(host) {
        return Err("local url targets are not allowed");
    }
    Ok(url)
}

/// Validates a resolved IP for a download host.
pub fn validate_resolved_download_ip(ip: IpAddr) -> bool {
    !is_blocked_ip(ip)
}

/// Builds a safe RFC 5987 Content-Disposition value from an untrusted filename.
pub fn content_disposition(disposition: &str, filename: &str) -> String {
    let cleaned: String = filename
        .chars()
        .filter(|c| !c.is_control() && *c != '"' && *c != '\\' && *c != '/')
        .take(200)
        .collect();
    let mut fallback: String = cleaned
        .chars()
        .map(|c| {
            if c.is_ascii_graphic() || c == ' ' {
                c
            } else {
                '_'
            }
        })
        .collect();
    if fallback.trim().is_empty() {
        fallback = "download".to_string();
    }

    let mut encoded = String::with_capacity(cleaned.len());
    for byte in cleaned.as_bytes() {
        let b = *byte;
        if b.is_ascii_alphanumeric()
            || matches!(
                b,
                b'!' | b'#' | b'$' | b'&' | b'+' | b'-' | b'.' | b'^' | b'_' | b'`' | b'|' | b'~'
            )
        {
            encoded.push(b as char);
        } else {
            encoded.push_str(&format!("%{:02X}", b));
        }
    }
    if encoded.is_empty() {
        encoded.push_str("download");
    }
    format!(
        "{}; filename=\"{}\"; filename*=UTF-8''{}",
        disposition, fallback, encoded
    )
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn validates_ids_and_tokens() {
        assert!(is_safe_id("abc123"));
        assert!(is_safe_id("a-b_c"));
        assert!(!is_safe_id(""));
        assert!(!is_safe_id("."));
        assert!(!is_safe_id(".."));
        assert!(!is_safe_id("a/b"));
        assert!(!is_safe_id("a b"));
        assert!(is_valid_share_token(&"a".repeat(64)));
        assert!(!is_valid_share_token("short"));
        assert!(!is_valid_share_token("abc' OR 1=1"));
    }

    #[test]
    fn validates_file_types_against_mime() {
        assert!(validate_file_type("text/plain", "document"));
        assert!(validate_file_type("application/pdf", "application"));
        assert!(validate_file_type("video/mp4", "video"));
        assert!(validate_file_type("audio/mpeg", "audio"));
        assert!(validate_file_type("image/png", "image"));
        assert!(validate_file_type("application/octet-stream", "other"));
        assert!(!validate_file_type("video/mp4", "document"));
        assert!(!validate_file_type("image/png", "video"));
        assert!(!validate_file_type("text/plain", "video"));
        assert!(!validate_file_type("text/plain", "weird"));
    }

    #[test]
    fn validates_download_format_and_passphrase() {
        assert!(validate_download_format("bv*+ba/b"));
        assert!(validate_download_format("bestaudio"));
        assert!(validate_download_format(
            "bestvideo[height<=1080]+bestaudio/best"
        ));
        assert!(!validate_download_format(""));
        assert!(!validate_download_format("--exec=touch /tmp/x"));
        assert!(!validate_download_format("best; rm -rf /"));
        assert!(!validate_download_format("a\nb"));
        assert!(validate_passphrase("atlas-test-song-passphrase"));
        assert!(!validate_passphrase("short"));
        assert!(!validate_passphrase(&"a".repeat(MAX_PASSPHRASE_LEN + 1)));
    }

    #[test]
    fn blocks_private_and_local_targets() {
        assert!(is_blocked_ip("127.0.0.1".parse().unwrap()));
        assert!(is_blocked_ip("10.1.2.3".parse().unwrap()));
        assert!(is_blocked_ip("172.16.0.1".parse().unwrap()));
        assert!(is_blocked_ip("192.168.1.1".parse().unwrap()));
        assert!(is_blocked_ip("169.254.169.254".parse().unwrap()));
        assert!(is_blocked_ip("100.64.0.1".parse().unwrap()));
        assert!(is_blocked_ip("::1".parse().unwrap()));
        assert!(is_blocked_ip("fc00::1".parse().unwrap()));
        assert!(is_blocked_ip("fe80::1".parse().unwrap()));
        assert!(is_blocked_ip("::ffff:127.0.0.1".parse().unwrap()));
        assert!(is_blocked_ip("2001:db8::1".parse().unwrap()));
        assert!(is_blocked_ip("64:ff9b::7f00:1".parse().unwrap()));
        assert!(!is_blocked_ip("8.8.8.8".parse().unwrap()));
        assert!(!is_blocked_ip("2001:4860:4860::8888".parse().unwrap()));

        assert!(validate_download_url_syntax("https://example.com/video").is_ok());
        assert!(validate_download_url_syntax("http://localhost:8090").is_err());
        assert!(validate_download_url_syntax("http://127.0.0.1/").is_err());
        assert!(validate_download_url_syntax("http://[::1]/").is_err());
        assert!(validate_download_url_syntax("http://[::ffff:127.0.0.1]/").is_err());
        assert!(validate_download_url_syntax("http://[fc00::1]/").is_err());
        assert!(validate_download_url_syntax("https://service.internal/").is_err());
        assert!(validate_download_url_syntax("file:///etc/passwd").is_err());
        assert!(validate_download_url_syntax("ftp://example.com/a").is_err());
        assert!(validate_download_url_syntax("https://user:pass@example.com/").is_err());
        assert!(validate_download_url_syntax("https://").is_err());
    }

    #[test]
    fn builds_safe_content_disposition() {
        let normal = content_disposition("inline", "test.txt");
        assert!(normal.contains("filename=\"test.txt\""));
        assert!(normal.contains("filename*=UTF-8''test.txt"));

        let evil = content_disposition("attachment", "bad\r\nX-Evil: 1\".txt");
        assert!(!evil.contains('\r'));
        assert!(!evil.contains('\n'));
        assert!(!evil.contains("\"\""));
        assert!(evil.contains("filename=\"badX-Evil: 1.txt\""));

        let unicode = content_disposition("inline", "café.txt");
        assert!(unicode.contains("filename*=UTF-8''caf%C3%A9.txt"));
        let empty = content_disposition("inline", "");
        assert!(empty.contains("filename=\"download\""));
    }
}

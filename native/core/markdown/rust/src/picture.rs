use alloc::vec;
use alloc::vec::Vec;

use crate::model::Picture;
use crate::text::*;

// -- PathChipScanner -------------------------------------------------------------------------------------------

fn segment_char(c: u16) -> bool {
    (b'A' as u16..=b'Z' as u16).contains(&c)
        || (b'a' as u16..=b'z' as u16).contains(&c)
        || (b'0' as u16..=b'9' as u16).contains(&c)
        || matches!(c, 0x5F | 0x2E | 0x40 | 0x2B | 0x2D) // _ . @ + -
}

fn match_segments_after_prefix(rest: &[u16]) -> bool {
    // Optional `:\d{1,6}` suffix at the very end.
    let mut body = rest;
    if let Some(colon) = rest.iter().position(|&c| c == 0x3A) {
        let digits = &rest[colon + 1..];
        if digits.is_empty()
            || digits.len() > 6
            || !digits.iter().all(|&c| (0x30..=0x39).contains(&c))
        {
            return false;
        }
        if digits.iter().any(|&c| c == 0x3A) {
            return false;
        }
        body = &rest[..colon];
    }
    if body.is_empty() {
        return false;
    }
    let mut parts: Vec<&[u16]> = body.split(|&c| c == 0x2F).collect();
    if parts.len() < 2 {
        return false;
    }
    for part in parts.drain(..) {
        if part.is_empty() || !part.iter().all(|&c| segment_char(c)) {
            return false;
        }
    }
    true
}

pub fn looks_like_file_path(s: &[u16]) -> bool {
    if s.len() < 4 || s.len() > 300 || contains_str(s, "://") {
        return false;
    }
    // Regex: (?:~/|\.{0,2}/)?[seg]+(?:/[seg]+)+(?::\d{1,6})?
    const PREFIXES: [&[u8]; 4] = [b"../", b"./", b"/", b"~/"];
    let mut matched = false;
    for prefix in PREFIXES.iter() {
        if starts_with_ascii(s, prefix) && match_segments_after_prefix(&s[prefix.len()..]) {
            matched = true;
            break;
        }
    }
    if !matched && !match_segments_after_prefix(s) {
        return false;
    }
    if starts_with_ascii(s, b"/") || starts_with_ascii(s, b"~/") || starts_with_ascii(s, b"./") {
        return true;
    }
    // A relative path without an anchor must end in an extension of 1..8 characters after the last dot.
    let (path, _) = strip_line_suffix(s);
    let name = match path.iter().rposition(|&c| c == 0x2F) {
        Some(at) => &path[at + 1..],
        None => &path[..],
    };
    let dot = match name.iter().rposition(|&c| c == 0x2E) {
        Some(d) if d > 0 => d,
        _ => return false,
    };
    dot + 1 < name.len() && name.len() - dot <= 9
}

pub fn strip_line_suffix(s: &[u16]) -> (Vec<u16>, Option<i32>) {
    let mut k = s.len();
    while k > 0 && (0x30..=0x39).contains(&s[k - 1]) {
        k -= 1;
    }
    let digits = s.len() - k;
    if (1..=6).contains(&digits) && k > 0 && s[k - 1] == 0x3A {
        if let Some(n) = parse_digits(&s[k..], 10) {
            return (s[..k - 1].to_vec(), Some(n));
        }
    }
    (s.to_vec(), None)
}

pub fn looks_like_bare_file_name(s: &[u16]) -> bool {
    if s.len() < 4 || s.len() > 300 {
        return false;
    }
    // Optional trailing `:\d{1,6}` (the base classes contain no colon).
    let mut base = s;
    if let Some(colon) = s.iter().position(|&c| c == 0x3A) {
        let digits = &s[colon + 1..];
        if digits.is_empty()
            || digits.len() > 6
            || !digits.iter().all(|&c| (0x30..=0x39).contains(&c))
            || s[colon + 1..].iter().any(|&c| c == 0x3A)
        {
            return false;
        }
        base = &s[..colon];
    }
    if base.len() < 3 {
        return false;
    }
    let first = base[0];
    let first_ok = (b'A' as u16..=b'Z' as u16).contains(&first)
        || (b'a' as u16..=b'z' as u16).contains(&first)
        || (b'0' as u16..=b'9' as u16).contains(&first)
        || matches!(first, 0x5F | 0x40 | 0x2B | 0x2D);
    if !first_ok || !base[1..].iter().all(|&c| segment_char(c)) {
        return false;
    }
    let dot = match base.iter().rposition(|&c| c == 0x2E) {
        Some(d) if d > 0 => d,
        _ => return false,
    };
    let ext = &base[dot + 1..];
    if ext.is_empty() {
        return false;
    }
    let all_alnum = ext.iter().all(|&c| {
        (b'A' as u16..=b'Z' as u16).contains(&c)
            || (b'a' as u16..=b'z' as u16).contains(&c)
            || (b'0' as u16..=b'9' as u16).contains(&c)
    });
    let has_letter = ext.iter().any(|&c| {
        (b'A' as u16..=b'Z' as u16).contains(&c) || (b'a' as u16..=b'z' as u16).contains(&c)
    });
    if !all_alnum || !has_letter {
        return false;
    }
    // name.length - lastIndexOf('.') - 1 <= 8
    base.len() - dot - 1 <= 8
}

pub fn looks_like_chat_file(s: &[u16]) -> bool {
    looks_like_file_path(s) || looks_like_bare_file_name(s)
}

// -- picture scanner -------------------------------------------------------------------------------------------

pub struct PicturePart {
    pub text: Option<Vec<u16>>,
    pub picture: Option<Picture>,
}

fn eq_ascii_lower(s: &[u16], lower: &[u8]) -> bool {
    s.len() == lower.len()
        && s.iter()
            .zip(lower)
            .all(|(&c, &b)| ascii_lower(c) == b as u16)
}

fn is_attachment_id(target: &[u16]) -> bool {
    if target.len() < 32 || target.len() > 128 {
        return false;
    }
    target.iter().all(|&c| {
        (0x30..=0x39).contains(&c) || (0x61..=0x66).contains(&c) || (0x41..=0x46).contains(&c)
    })
}

fn image_extension_at_end(path: &[u16]) -> bool {
    const NAMES: [&[u8]; 14] = [
        b"png", b"jpg", b"jpeg", b"gif", b"webp", b"bmp", b"wbmp", b"svg", b"heic", b"heif",
        b"avif", b"tif", b"tiff", b"ico",
    ];
    for name in NAMES.iter() {
        let need = 1 + name.len();
        if path.len() >= need && path[path.len() - need] == 0x2E {
            let tail = &path[path.len() - name.len()..];
            if tail
                .iter()
                .zip(name.iter())
                .all(|(&c, &b)| ascii_lower(c) == b as u16)
            {
                return true;
            }
        }
    }
    false
}

fn percent_decode(text: &[u16]) -> Option<Vec<u16>> {
    if !text.iter().any(|&c| c == 0x25) {
        return Some(text.to_vec());
    }
    let mut bytes = Vec::new();
    let mut i = 0;
    while i < text.len() {
        let c = text[i];
        if c > 127 {
            return None;
        }
        if c == 0x25 {
            if i + 3 > text.len() {
                return None;
            }
            let a = text[i + 1];
            let b = text[i + 2];
            let hex = |x: u16| -> Option<u8> {
                if (0x30..=0x39).contains(&x) {
                    Some((x - 0x30) as u8)
                } else if (0x61..=0x66).contains(&x) {
                    Some((x - 0x61 + 10) as u8)
                } else if (0x41..=0x46).contains(&x) {
                    Some((x - 0x41 + 10) as u8)
                } else {
                    None
                }
            };
            bytes.push(hex(a)? * 16 + hex(b)?);
            i += 3;
        } else {
            bytes.push(c as u8);
            i += 1;
        }
    }
    decode_utf8_strict(&bytes)
}

fn parse_scheme(text: &[u16]) -> Option<(Vec<u16>, usize)> {
    if text.is_empty() {
        return None;
    }
    let first = text[0];
    if !((0x41..=0x5A).contains(&first) || (0x61..=0x7A).contains(&first)) {
        return None;
    }
    let mut i = 1;
    while i < text.len() {
        let c = text[i];
        let allowed = (0x41..=0x5A).contains(&c)
            || (0x61..=0x7A).contains(&c)
            || (0x30..=0x39).contains(&c)
            || matches!(c, 0x2B | 0x2E | 0x2D);
        if !allowed {
            break;
        }
        i += 1;
    }
    if i < text.len() && text[i] == 0x3A {
        Some((text[..i].to_vec(), i + 1))
    } else {
        None
    }
}

struct SimpleUri {
    scheme: Vec<u16>,
    host: Vec<u16>,
    path: Vec<u16>,
}

fn parse_uri(text: &[u16]) -> Option<SimpleUri> {
    let mut rest: Vec<u16> = text.to_vec();
    let mut scheme: Vec<u16> = Vec::new();
    if let Some((s, after)) = parse_scheme(text) {
        scheme = s;
        rest = text[after..].to_vec();
    }
    if let Some(hash) = rest.iter().position(|&c| c == 0x23) {
        rest.truncate(hash);
    }
    if let Some(query) = rest.iter().position(|&c| c == 0x3F) {
        rest.truncate(query);
    }
    let mut host = Vec::new();
    let mut port: Option<i32> = None;
    if rest.len() >= 2 && rest[0] == 0x2F && rest[1] == 0x2F {
        let authority_end = rest[2..]
            .iter()
            .position(|&c| c == 0x2F)
            .map(|p| p + 2)
            .unwrap_or(rest.len());
        let mut authority = rest[2..authority_end].to_vec();
        rest = rest[authority_end..].to_vec();
        if let Some(at) = authority.iter().rposition(|&c| c == 0x40) {
            authority = authority[at + 1..].to_vec();
        }
        let port_at: isize = if authority.first() == Some(&0x5B) {
            // indexOf("]:") + 1 when present
            let mut found: isize = -1;
            let mut i = 0;
            while i + 1 < authority.len() {
                if authority[i] == 0x5D && authority[i + 1] == 0x3A {
                    found = i as isize + 1;
                    break;
                }
                i += 1;
            }
            found
        } else {
            authority
                .iter()
                .rposition(|&c| c == 0x3A)
                .map(|p| p as isize)
                .unwrap_or(-1)
        };
        if port_at >= 0 {
            let pa = port_at as usize;
            let digits = &authority[pa + 1..];
            if !digits.is_empty() {
                let p = parse_digits(digits, 10)?;
                port = Some(p);
            }
            authority.truncate(pa);
        }
        host = authority.iter().map(|&c| ascii_lower(c)).collect();
    }
    let _ = port;
    Some(SimpleUri {
        scheme,
        host,
        path: rest,
    })
}

fn web_address(value: Option<&[u16]>) -> Option<Vec<u16>> {
    let raw = value?;
    let text = trim(raw);
    if text.is_empty() || text.len() > 2048 {
        return None;
    }
    let uri = parse_uri(text)?;
    if uri.host.is_empty() {
        return None;
    }
    if !(eq_ascii_lower(&uri.scheme, b"http") || eq_ascii_lower(&uri.scheme, b"https")) {
        return None;
    }
    Some(text.to_vec())
}

fn path_of(target: &[u16]) -> Option<Vec<u16>> {
    if target.is_empty() || target.len() > 1024 {
        return None;
    }
    let found_scheme = parse_scheme(target).map(|(s, _)| s);
    let path: Vec<u16> = match &found_scheme {
        None => {
            if target.len() >= 2 && target[0] == 0x2F && target[1] == 0x2F {
                return None;
            }
            target.to_vec()
        }
        Some(scheme) => {
            if !eq_ascii_lower(scheme, b"file") {
                return None;
            }
            let uri = parse_uri(target)?;
            if (!uri.host.is_empty() && !eq_ascii_lower(&uri.host, b"localhost"))
                || uri.path.is_empty()
            {
                return None;
            }
            uri.path
        }
    };
    let decoded = percent_decode(&path)?;
    if decoded
        .iter()
        .any(|&c| c <= 0x1F || matches!(c, 0x5C | 0x3A | 0x3F | 0x23))
    {
        return None;
    }
    if !image_extension_at_end(&decoded) && !looks_like_file_path(&decoded) {
        return None;
    }
    if decoded.contains(&0x2F) {
        Some(decoded)
    } else {
        let mut out = u16s("./");
        out.extend_from_slice(&decoded);
        Some(out)
    }
}

fn classify(alt: &[u16], target: &[u16], href: Option<&[u16]>) -> Picture {
    let is_attachment = is_attachment_id(target);
    let path = if is_attachment { None } else { path_of(target) };
    let web = if is_attachment {
        None
    } else {
        web_address(href).or_else(|| web_address(Some(target)))
    };
    let kind = if path.is_some() {
        0
    } else if web.is_some() {
        1
    } else {
        2
    };
    Picture {
        alt: trim(alt).to_vec(),
        target: target.to_vec(),
        kind,
        path,
        url: if kind == 1 { web } else { None },
    }
}

fn closing_bracket(s: &[u16], open: usize) -> isize {
    let mut depth: i32 = 0;
    let mut i = open;
    while i < s.len() {
        match s[i] {
            0x0A => return -1,
            0x5C => i += 1,
            0x5B => depth += 1,
            0x5D => {
                depth -= 1;
                if depth == 0 {
                    return i as isize;
                }
            }
            _ => {}
        }
        i += 1;
    }
    -1
}

fn is_st_or_tab(c: u16) -> bool {
    c == 0x20 || c == 0x09
}

/// `(target, index after ')')`
fn destination_at(s: &[u16], open: usize) -> Option<(Vec<u16>, usize)> {
    let mut i = open + 1;
    while i < s.len() && is_st_or_tab(s[i]) {
        i += 1;
    }
    let target: Vec<u16>;
    if i < s.len() && s[i] == 0x3C {
        let close = index_of_char_from(s, 0x3E, i + 1)?;
        if s[i..close].contains(&0x0A) {
            return None;
        }
        target = s[i + 1..close].to_vec();
        i = close + 1;
    } else {
        let begin = i;
        let mut depth: i32 = 0;
        while i < s.len() && !is_st_or_tab(s[i]) && s[i] != 0x0A {
            let c = s[i];
            if c == 0x5C && i + 1 < s.len() {
                i += 1;
            } else if c == 0x28 {
                depth += 1;
            } else if c == 0x29 {
                if depth == 0 {
                    break;
                }
                depth -= 1;
            }
            i += 1;
        }
        target = s[begin..i].to_vec();
    }
    while i < s.len() && is_st_or_tab(s[i]) {
        i += 1;
    }
    if i < s.len() && (s[i] == 0x22 || s[i] == 0x27) {
        let quote = s[i];
        let close = index_of_char_from(s, quote, i + 1)?;
        i = close + 1;
        while i < s.len() && is_st_or_tab(s[i]) {
            i += 1;
        }
    }
    if i >= s.len() || s[i] != 0x29 {
        return None;
    }
    Some((trim(&target).to_vec(), i + 1))
}

fn image_at(s: &[u16], start: usize) -> Option<(Picture, usize)> {
    if !starts_with_str(&s[start..], "![") {
        return None;
    }
    let alt_end = closing_bracket(s, start + 1);
    if alt_end < 0 {
        return None;
    }
    let alt_end = alt_end as usize;
    if alt_end + 1 >= s.len() || s[alt_end + 1] != 0x28 {
        return None;
    }
    let (target, after) = destination_at(s, alt_end + 1)?;
    Some((classify(&s[start + 2..alt_end], &target, None), after))
}

fn linked_image_at(s: &[u16], start: usize) -> Option<(Picture, usize)> {
    let (inner, close) = image_at(s, start + 1)?;
    if close + 1 >= s.len() || s[close] != 0x5D || s[close + 1] != 0x28 {
        return None;
    }
    let (href, after) = destination_at(s, close + 1)?;
    let pic = classify(&inner.alt, &inner.target, Some(&href));
    Some((pic, after))
}

pub fn scan(source: &[u16]) -> Vec<PicturePart> {
    if !contains_str(source, "![") {
        return vec![PicturePart {
            text: Some(source.to_vec()),
            picture: None,
        }];
    }
    let mut parts = Vec::new();
    let mut text_start = 0usize;
    let mut i = 0usize;
    while i < source.len() {
        let c = source[i];
        if c == 0x60 {
            let close = index_of_char_from(source, 0x60, i + 1);
            i = match close {
                Some(close) => close + 1,
                None => i + 1,
            };
            continue;
        }
        let found = if c == 0x21 && starts_with_str(&source[i..], "![") {
            image_at(source, i)
        } else if c == 0x5B && starts_with_str(&source[i..], "[![") {
            linked_image_at(source, i)
        } else {
            None
        };
        let Some((pic, end)) = found else {
            i += 1;
            continue;
        };
        if i > text_start {
            parts.push(PicturePart {
                text: Some(source[text_start..i].to_vec()),
                picture: None,
            });
        }
        parts.push(PicturePart {
            text: None,
            picture: Some(pic),
        });
        i = end;
        text_start = i;
    }
    if text_start < source.len() {
        parts.push(PicturePart {
            text: Some(source[text_start..].to_vec()),
            picture: None,
        });
    }
    parts
}

pub fn only(line: &[u16]) -> Option<Vec<Picture>> {
    if !contains_str(line, "![") {
        return None;
    }
    let mut pictures = Vec::new();
    for part in scan(line) {
        if let Some(p) = part.picture {
            pictures.push(p);
        } else if let Some(text) = part.text {
            if !is_blank(&text) {
                return None;
            }
        }
    }
    if pictures.is_empty() {
        None
    } else {
        Some(pictures)
    }
}

fn unfinished_match(s: &[u16]) -> bool {
    // !\[[^\]\n]*(?:\](?:\([^)\n]*)?)?  matched entirely.
    if !starts_with_str(s, "![") {
        return false;
    }
    let mut i = 2;
    while i < s.len() && s[i] != 0x5D && s[i] != 0x0A {
        i += 1;
    }
    if i >= s.len() {
        return true;
    }
    if s[i] == 0x0A {
        return false;
    }
    // s[i] == ']'
    i += 1;
    if i >= s.len() {
        return true;
    }
    if s[i] == 0x28 {
        i += 1;
        while i < s.len() && s[i] != 0x29 && s[i] != 0x0A {
            i += 1;
        }
        i >= s.len()
    } else {
        false
    }
}

pub fn without_unfinished(line: &[u16]) -> Vec<u16> {
    let pat = u16s("![");
    if let Some(at) = last_index_of_sub(line, &pat) {
        if unfinished_match(&line[at..]) {
            return line[..at].to_vec();
        }
    }
    line.to_vec()
}

// Keep warnings about the unused preview array out of release builds.
#[allow(dead_code)]
fn _unused(_: Option<(Vec<u16>, Option<i32>, Option<Vec<u16>>, Vec<u16>)>) {}

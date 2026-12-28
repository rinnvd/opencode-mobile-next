use alloc::vec::Vec;

use crate::tables::{is_kotlin_ws, is_letter_or_digit, is_punct_symbol};

pub const NL: u16 = b'\n' as u16;

pub fn u16s(s: &str) -> Vec<u16> {
    s.encode_utf16().collect()
}

pub fn starts_with_str(hay: &[u16], needle: &str) -> bool {
    let n = needle.len();
    if hay.len() < n {
        return false;
    }
    hay[..n]
        .iter()
        .zip(needle.chars())
        .all(|(&a, b)| a == b as u16)
}

pub fn contains(hay: &[u16], needle: &[u16]) -> bool {
    find_from(hay, needle, 0).is_some()
}

pub fn contains_str(hay: &[u16], needle: &str) -> bool {
    if needle.is_ascii() {
        let bytes = needle.as_bytes();
        if bytes.is_empty() {
            return true;
        }
        if bytes.len() > hay.len() {
            return false;
        }
        let first = bytes[0] as u16;
        let last = hay.len() - bytes.len();
        let mut i = 0;
        while i <= last {
            if hay[i] == first
                && hay[i..i + bytes.len()]
                    .iter()
                    .zip(bytes)
                    .all(|(&c, &b)| c == b as u16)
            {
                return true;
            }
            i += 1;
        }
        false
    } else {
        let pat: Vec<u16> = needle.encode_utf16().collect();
        contains(hay, &pat)
    }
}

/// First index `>= from` of `needle` in `hay`.
pub fn find_from(hay: &[u16], needle: &[u16], from: usize) -> Option<usize> {
    if needle.is_empty() {
        return Some(from.min(hay.len()));
    }
    if from >= hay.len() || needle.len() > hay.len() - from {
        return None;
    }
    let last = hay.len() - needle.len();
    let mut i = from;
    while i <= last {
        if hay[i] == needle[0] && &hay[i..i + needle.len()] == needle {
            return Some(i);
        }
        i += 1;
    }
    None
}

pub fn index_of_char_from(hay: &[u16], c: u16, from: usize) -> Option<usize> {
    if from >= hay.len() {
        return None;
    }
    hay[from..].iter().position(|&x| x == c).map(|p| p + from)
}

pub fn last_index_of_char(hay: &[u16], c: u16) -> Option<usize> {
    hay.iter().rposition(|&x| x == c)
}

pub fn last_index_of_sub(hay: &[u16], needle: &[u16]) -> Option<usize> {
    if needle.is_empty() {
        return Some(hay.len());
    }
    if needle.len() > hay.len() {
        return None;
    }
    let mut i = hay.len() - needle.len() + 1;
    while i > 0 {
        i -= 1;
        if &hay[i..i + needle.len()] == needle {
            return Some(i);
        }
    }
    None
}

/// Kotlin `String.split('\n')`: separators removed, trailing empty parts kept, empty input one part.
pub fn split_lines(s: &[u16]) -> Vec<&[u16]> {
    let mut out = Vec::new();
    let mut start = 0;
    let mut i = 0;
    while i < s.len() {
        if s[i] == NL {
            out.push(&s[start..i]);
            start = i + 1;
        }
        i += 1;
    }
    out.push(&s[start..]);
    out
}

pub fn is_java_regex_ws(c: u16) -> bool {
    matches!(c, 0x20 | 0x09 | 0x0A | 0x0B | 0x0C | 0x0D)
}

/// Kotlin `Char.isWhitespace()`: Java `Character.isWhitespace || isSpaceChar`.
pub fn is_ws(c: u16) -> bool {
    is_kotlin_ws(c)
}

pub fn is_letter_digit(c: u16) -> bool {
    if c < 128 {
        return (c >= b'0' as u16 && c <= b'9' as u16)
            || (c >= b'a' as u16 && c <= b'z' as u16)
            || (c >= b'A' as u16 && c <= b'Z' as u16);
    }
    is_letter_or_digit(c)
}

pub fn is_punct(c: u16) -> bool {
    is_punct_symbol(c)
}

pub fn is_ascii_punct(c: u16) -> bool {
    (0x21..=0x2F).contains(&c)
        || (0x3A..=0x40).contains(&c)
        || (0x5B..=0x60).contains(&c)
        || (0x7B..=0x7E).contains(&c)
}

pub fn trim_start(s: &[u16]) -> &[u16] {
    let mut i = 0;
    while i < s.len() && is_ws(s[i]) {
        i += 1;
    }
    &s[i..]
}

pub fn trim_end(s: &[u16]) -> &[u16] {
    let mut j = s.len();
    while j > 0 && is_ws(s[j - 1]) {
        j -= 1;
    }
    &s[..j]
}

pub fn trim(s: &[u16]) -> &[u16] {
    trim_end(trim_start(s))
}

pub fn is_blank(s: &[u16]) -> bool {
    s.iter().all(|&c| is_ws(c))
}

pub fn ascii_lower(c: u16) -> u16 {
    if (b'A' as u16..=b'Z' as u16).contains(&c) {
        c + 32
    } else {
        c
    }
}

pub fn eq_ascii_ci(s: &[u16], ascii: &[u8]) -> bool {
    s.len() == ascii.len()
        && s.iter()
            .zip(ascii)
            .all(|(&c, &b)| ascii_lower(c) == b as u16)
}

pub fn starts_with_ascii(s: &[u16], ascii: &[u8]) -> bool {
    s.len() >= ascii.len()
        && s[..ascii.len()]
            .iter()
            .zip(ascii)
            .all(|(&c, &b)| c == b as u16)
}

pub fn parse_digits(s: &[u16], radix: u32) -> Option<i32> {
    if s.is_empty() {
        return None;
    }
    let mut value: i64 = 0;
    for &c in s {
        let d = match c {
            0x30..=0x39 => (c - 0x30) as u32,
            0x61..=0x66 => (c - 0x61 + 10) as u32,
            0x41..=0x46 => (c - 0x41 + 10) as u32,
            _ => return None,
        };
        if d >= radix {
            return None;
        }
        value = value * radix as i64 + d as i64;
        if value > i32::MAX as i64 {
            return None;
        }
    }
    Some(value as i32)
}

/// Strict UTF-8 decoding (Kotlin `decodeToString(throwOnInvalidSequence = true)`).
pub fn decode_utf8_strict(bytes: &[u8]) -> Option<Vec<u16>> {
    let mut out = Vec::new();
    let mut i = 0;
    while i < bytes.len() {
        let b0 = bytes[i];
        if b0 < 0x80 {
            out.push(b0 as u16);
            i += 1;
            continue;
        }
        let (len, mut cp, min) = if b0 & 0xE0 == 0xC0 {
            (2usize, (b0 & 0x1F) as u32, 0x80u32)
        } else if b0 & 0xF0 == 0xE0 {
            (3usize, (b0 & 0x0F) as u32, 0x800u32)
        } else if b0 & 0xF8 == 0xF0 {
            (4usize, (b0 & 0x07) as u32, 0x10000u32)
        } else {
            return None;
        };
        if i + len > bytes.len() {
            return None;
        }
        let mut k = 1;
        while k < len {
            let b = bytes[i + k];
            if b & 0xC0 != 0x80 {
                return None;
            }
            cp = (cp << 6) | (b & 0x3F) as u32;
            k += 1;
        }
        if cp < min || cp > 0x10FFFF || (0xD800..=0xDFFF).contains(&cp) {
            return None;
        }
        if cp < 0x10000 {
            out.push(cp as u16);
        } else {
            let v = cp - 0x10000;
            out.push((0xD800 + (v >> 10)) as u16);
            out.push((0xDC00 + (v & 0x3FF)) as u16);
        }
        i += len;
    }
    Some(out)
}

/// Joins pieces with a one-code-unit separator.
pub fn join_with(parts: &[Vec<u16>], sep: u16) -> Vec<u16> {
    let mut out = Vec::new();
    for (i, part) in parts.iter().enumerate() {
        if i > 0 {
            out.push(sep);
        }
        out.extend_from_slice(part);
    }
    out
}

/// Drops the first `n` code units, clamping at the length.
pub fn drop_first(s: &[u16], n: usize) -> &[u16] {
    if n >= s.len() {
        &[]
    } else {
        &s[n..]
    }
}

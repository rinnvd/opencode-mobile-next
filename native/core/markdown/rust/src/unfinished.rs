use alloc::vec;
use alloc::vec::Vec;

use crate::inline::leftover_views;
use crate::text::*;

fn has_line_terminator(c: u16) -> bool {
    matches!(c, 0x0A | 0x0D | 0x2028 | 0x2029)
}

/// Regex `^(?:[ \t]*>)*[ \t]*(`{3,}|~{3,})(DOT*)$END`: returns (marker, rest).
fn fence_find(line: &[u16]) -> Option<(&[u16], &[u16])> {
    let mut i = 0usize;
    loop {
        // [ \t]* then '>'
        let mut j = i;
        while j < line.len() && (line[j] == 0x20 || line[j] == 0x09) {
            j += 1;
        }
        if j < line.len() && line[j] == 0x3E {
            i = j + 1;
            continue;
        }
        break;
    }
    while i < line.len() && (line[i] == 0x20 || line[i] == 0x09) {
        i += 1;
    }
    let c = *line.get(i)?;
    if c != 0x60 && c != 0x7E {
        return None;
    }
    let start = i;
    while i < line.len() && line[i] == c {
        i += 1;
    }
    if i - start < 3 {
        return None;
    }
    let marker = &line[start..i];
    let rest = &line[i..];
    if rest.iter().any(|&x| has_line_terminator(x)) {
        return None;
    }
    Some((marker, rest))
}

pub(crate) fn in_open_fence(before: &[u16], last: &[u16]) -> bool {
    if !contains_str(before, "```") && !contains_str(before, "~~~") {
        return fence_find(last).is_some();
    }
    let mut open: Option<Vec<u16>> = None;
    for line in split_lines(before) {
        let Some((marker, rest)) = fence_find(line) else {
            continue;
        };
        match &open {
            None => {
                if !(marker[0] == 0x60 && rest.contains(&0x60)) {
                    open = Some(marker.to_vec());
                }
            }
            Some(o) => {
                if marker[0] == o[0] && marker.len() >= o.len() && is_blank(rest) {
                    open = None;
                }
            }
        }
    }
    open.is_some() || fence_find(last).is_some()
}

pub(crate) fn close_last(
    previous: Option<&[u16]>,
    last: &[u16],
    in_fence: impl Fn() -> bool,
) -> Vec<u16> {
    if is_blank(last) {
        return last.to_vec();
    }
    if in_fence() {
        return last.to_vec();
    }
    if let Some(prev) = previous {
        if trim_start(last).starts_with(&[0x7C]) {
            if trim_start(prev).starts_with(&[0x7C])
                && last.iter().filter(|&&c| c == 0x7C).count() < 2
            {
                return Vec::new();
            }
        }
    }
    close_line(last)
}

fn prefix_len(line: &[u16]) -> usize {
    let mut i = 0usize;
    while i < line.len() && is_java_regex_ws(line[i]) {
        i += 1;
    }
    loop {
        let start = i;
        let c = match line.get(i) {
            Some(&c) => c,
            None => break,
        };
        if c == 0x23 {
            let mut h = i;
            while h < line.len() && h - i < 6 && line[h] == 0x23 {
                h += 1;
            }
            if h > i && h < line.len() && is_java_regex_ws(line[h]) {
                let mut w = h;
                while w < line.len() && is_java_regex_ws(line[w]) {
                    w += 1;
                }
                i = w;
                continue;
            }
        } else if c == 0x3E {
            if i + 1 < line.len() && is_java_regex_ws(line[i + 1]) {
                let mut w = i + 1;
                while w < line.len() && is_java_regex_ws(line[w]) {
                    w += 1;
                }
                i = w;
            } else {
                i += 1;
            }
            continue;
        } else if c == 0x2D || c == 0x2A || c == 0x2B {
            if i + 1 < line.len() && is_java_regex_ws(line[i + 1]) {
                let mut w = i + 1;
                while w < line.len() && is_java_regex_ws(line[w]) {
                    w += 1;
                }
                i = w;
                continue;
            }
        } else if (0x30..=0x39).contains(&c) {
            let mut d = i;
            while d < line.len() && d - i < 9 && (0x30..=0x39).contains(&line[d]) {
                d += 1;
            }
            if d < line.len()
                && d > i
                && (line[d] == 0x2E || line[d] == 0x29)
                && d + 1 < line.len()
                && is_java_regex_ws(line[d + 1])
            {
                let mut w = d + 1;
                while w < line.len() && is_java_regex_ws(line[w]) {
                    w += 1;
                }
                i = w;
                continue;
            }
        }
        i = start;
        break;
    }
    i
}

fn close_line(line: &[u16]) -> Vec<u16> {
    if !line
        .iter()
        .any(|&c| matches!(c, 0x2A | 0x5F | 0x7E | 0x60 | 0x5B))
    {
        return line.to_vec();
    }
    let mut head_end = prefix_len(line);
    let mut head = line[..head_end].to_vec();
    let mut body = line[head_end..].to_vec();
    if trim_start(line).starts_with(&[0x7C]) {
        let at = last_index_of_char(line, 0x7C).map(|p| p + 1).unwrap_or(0);
        head_end = at;
        head = line[..head_end].to_vec();
        body = line[head_end..].to_vec();
    }
    let mut out = head;
    out.extend_from_slice(&close_body(&body));
    out
}

fn open_tick(s: &[u16]) -> isize {
    let mut i = 0usize;
    while i < s.len() {
        let c = s[i];
        if c == 0x5C {
            i += 2;
            continue;
        }
        if c != 0x60 {
            i += 1;
            continue;
        }
        let mut run = i;
        while run < s.len() && s[run] == 0x60 {
            run += 1;
        }
        if run - i > 1 {
            i = run;
            continue;
        }
        match index_of_char_from(s, 0x60, i + 1) {
            None => return i as isize,
            Some(close) => i = close + 1,
        }
    }
    -1
}

fn is_word_before(c: u16) -> bool {
    (0x30..=0x39).contains(&c)
        || (0x41..=0x5A).contains(&c)
        || (0x61..=0x7A).contains(&c)
        || matches!(c, 0x5F | 0x5D | 0x29)
}

fn is_dart_int(t: &[u16]) -> bool {
    if t.is_empty() {
        return false;
    }
    let mut i = 0;
    if t[0] == 0x2B || t[0] == 0x2D {
        i = 1;
    }
    if i >= t.len() {
        return false;
    }
    // decimal digits+
    if t[i..].iter().all(|&c| (0x30..=0x39).contains(&c)) {
        return true;
    }
    // 0[xX][0-9a-fA-F]+
    if t.len() - i >= 3
        && t[i] == 0x30
        && (t[i + 1] == 0x78 || t[i + 1] == 0x58)
        && t[i + 2..].iter().all(|&c| {
            (0x30..=0x39).contains(&c) || (0x41..=0x46).contains(&c) || (0x61..=0x66).contains(&c)
        })
    {
        return true;
    }
    false
}

fn close_link(s: &[u16]) -> Vec<u16> {
    let at = match last_index_of_char(s, 0x5B) {
        Some(a) => a,
        None => return s.to_vec(),
    };
    if at > 0 && (s[at - 1] == 0x5C || s[at - 1] == 0x21) {
        return s.to_vec();
    }
    if open_tick(&s[..at]) >= 0 {
        return s.to_vec();
    }
    if at > 0 && is_word_before(s[at - 1]) {
        return s.to_vec();
    }
    let rest = &s[at + 1..];
    let close = rest.iter().position(|&c| c == 0x5D);
    let label: &[u16];
    match close {
        None => label = rest,
        Some(close) => {
            label = &rest[..close];
            let after = &rest[close + 1..];
            if !after.is_empty() && !starts_with_str(after, "(") {
                return s.to_vec();
            }
            if starts_with_str(after, "(")
                && (after.contains(&0x29) || after.iter().any(|&c| is_ws(c)))
            {
                return s.to_vec();
            }
        }
    }
    let t = trim(label);
    let empty_t = t.is_empty();
    if empty_t || eq_ascii_ci(t, b"x") || is_dart_int(t) {
        if empty_t && close.is_none() && !is_blank(&s[..at]) {
            return s[..at].to_vec();
        }
        return s.to_vec();
    }
    let mut out = s[..at].to_vec();
    out.extend_from_slice(label);
    out
}

fn final_terminator_start(s: &[u16]) -> usize {
    // Java's `$` (not MULTILINE) also matches before the final line terminator of the input.
    if s.is_empty() {
        return 0;
    }
    let n = s.len();
    if n >= 2 && s[n - 1] == 0x0A && s[n - 2] == 0x0D {
        return n - 2;
    }
    if matches!(s[n - 1], 0x0A | 0x0D | 0x85 | 0x2028 | 0x2029) {
        n - 1
    } else {
        n
    }
}

fn trailing_marks_removed(s: &[u16]) -> Vec<u16> {
    // Regex `(^|\s)[*_~]+$`, replace with `$1` (find/replace, so `$` may sit before a final terminator).
    let end = final_terminator_start(s);
    if end == 0 {
        return s.to_vec();
    }
    let mut run_start = end;
    while run_start > 0 && matches!(s[run_start - 1], 0x2A | 0x5F | 0x7E) {
        run_start -= 1;
    }
    if run_start == end {
        return s.to_vec();
    }
    if run_start == 0 {
        let mut out = Vec::with_capacity(s.len() - (end - run_start));
        out.extend_from_slice(&s[end..]);
        return out;
    }
    if !is_java_regex_ws(s[run_start - 1]) {
        return s.to_vec();
    }
    let mut out = Vec::with_capacity(s.len() - (end - run_start));
    out.extend_from_slice(&s[..run_start]);
    out.extend_from_slice(&s[end..]);
    out
}

fn close_emphasis(s: &[u16], stack: &mut Vec<Vec<u16>>) -> Vec<u16> {
    let mut out = trailing_marks_removed(s);
    let mut left = leftover_views(&out);
    if let Some(tail) = left.last() {
        if tail.mark != 0x5F
            && tail.count == tail.orig
            && tail.offset + tail.orig.max(0) as usize == out.len()
        {
            out.truncate(tail.offset);
            left = leftover_views(&out);
        }
    }
    let mut open: Vec<(usize, u16, i32, i32)> = left
        .iter()
        .filter(|l| l.open)
        .map(|l| (l.offset, l.mark, l.count, l.orig))
        .collect();
    while let Some(&(offset, _, _, orig)) = open.last() {
        if offset + orig.max(0) as usize >= out.len() {
            out.truncate(offset);
            open = leftover_views(&out)
                .iter()
                .filter(|l| l.open)
                .map(|l| (l.offset, l.mark, l.count, l.orig))
                .collect();
        } else {
            break;
        }
    }
    for (_, mark, count, _) in open {
        stack.push(vec![mark; count.max(0) as usize]);
    }
    out
}

fn close_body(body: &[u16]) -> Vec<u16> {
    let mut text = close_link(body);
    let tick = open_tick(&text);
    let mut code: Vec<u16> = Vec::new();
    if tick >= 0 {
        let tick = tick as usize;
        code = text[tick..].to_vec();
        text.truncate(tick);
        if code.len() == 1 {
            code.clear();
        } else {
            code.push(0x60);
        }
    }
    let mut stack: Vec<Vec<u16>> = Vec::new();
    let mut out = close_emphasis(&text, &mut stack);
    if !code.is_empty() {
        out.extend_from_slice(&code);
    }
    if !stack.is_empty() {
        let trimmed_len = trim_end(&out).len();
        let spaces = out[trimmed_len..].to_vec();
        out.truncate(trimmed_len);
        for closer in stack.iter().rev() {
            out.extend_from_slice(closer);
        }
        out.extend_from_slice(&spaces);
    }
    out
}

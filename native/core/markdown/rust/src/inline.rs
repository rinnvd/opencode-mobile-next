use alloc::collections::BTreeMap;
use alloc::vec;
use alloc::vec::Vec;

use crate::model::*;
use crate::picture::{looks_like_chat_file, scan as scan_pictures, strip_line_suffix};
use crate::text::*;

const PLACEHOLDER: u16 = 0xFFFC;

struct Leftover {
    offset: usize,
    mark: u16,
    count: i32,
    orig: i32,
    open: bool,
}

fn eq_str(s: &[u16], a: &str) -> bool {
    s.len() == a.len() && s.iter().zip(a.chars()).all(|(&c, ch)| c == ch as u16)
}

fn decode_entity(name: &[u16]) -> Option<Vec<u16>> {
    if name.is_empty() {
        return None;
    }
    if name[0] != 0x23 {
        let value: &str = match name {
            _ if eq_str(name, "amp") => "&",
            _ if eq_str(name, "lt") => "<",
            _ if eq_str(name, "gt") => ">",
            _ if eq_str(name, "quot") => "\"",
            _ if eq_str(name, "apos") => "'",
            _ if eq_str(name, "nbsp") => "\u{00A0}",
            _ if eq_str(name, "copy") => "\u{00A9}",
            _ if eq_str(name, "reg") => "\u{00AE}",
            _ if eq_str(name, "trade") => "\u{2122}",
            _ if eq_str(name, "hellip") => "\u{2026}",
            _ if eq_str(name, "mdash") => "\u{2014}",
            _ if eq_str(name, "ndash") => "\u{2013}",
            _ if eq_str(name, "lsquo") => "\u{2018}",
            _ if eq_str(name, "rsquo") => "\u{2019}",
            _ if eq_str(name, "ldquo") => "\u{201C}",
            _ if eq_str(name, "rdquo") => "\u{201D}",
            _ if eq_str(name, "laquo") => "\u{00AB}",
            _ if eq_str(name, "raquo") => "\u{00BB}",
            _ if eq_str(name, "bull") => "\u{2022}",
            _ if eq_str(name, "middot") => "\u{00B7}",
            _ if eq_str(name, "times") => "\u{00D7}",
            _ if eq_str(name, "divide") => "\u{00F7}",
            _ if eq_str(name, "deg") => "\u{00B0}",
            _ if eq_str(name, "plusmn") => "\u{00B1}",
            _ if eq_str(name, "larr") => "\u{2190}",
            _ if eq_str(name, "rarr") => "\u{2192}",
            _ if eq_str(name, "uarr") => "\u{2191}",
            _ if eq_str(name, "darr") => "\u{2193}",
            _ if eq_str(name, "harr") => "\u{2194}",
            _ if eq_str(name, "le") => "\u{2264}",
            _ if eq_str(name, "ge") => "\u{2265}",
            _ if eq_str(name, "ne") => "\u{2260}",
            _ if eq_str(name, "euro") => "\u{20AC}",
            _ if eq_str(name, "pound") => "\u{00A3}",
            _ if eq_str(name, "yen") => "\u{00A5}",
            _ if eq_str(name, "cent") => "\u{00A2}",
            _ if eq_str(name, "sect") => "\u{00A7}",
            _ if eq_str(name, "para") => "\u{00B6}",
            _ if eq_str(name, "check") => "\u{2713}",
            _ if eq_str(name, "hearts") => "\u{2665}",
            _ => return None,
        };
        return Some(u16s(value));
    }
    let hex = name.len() > 1 && (name[1] == 0x78 || name[1] == 0x58);
    let digits = &name[if hex { 2 } else { 1 }..];
    if digits.is_empty() || digits.len() > if hex { 6 } else { 7 } {
        return None;
    }
    let mut cp: u32 = 0;
    for &d in digits {
        let v = if (0x30..=0x39).contains(&d) {
            (d - 0x30) as u32
        } else if hex && (0x61..=0x66).contains(&d) {
            (d - 0x61 + 10) as u32
        } else if hex && (0x41..=0x46).contains(&d) {
            (d - 0x41 + 10) as u32
        } else {
            return None;
        };
        cp = cp * if hex { 16 } else { 10 } + v;
    }
    if cp == 0 || cp > 0x10FFFF || (0xD800..=0xDFFF).contains(&cp) {
        cp = 0xFFFD;
    }
    if cp < 0x10000 {
        Some(vec![cp as u16])
    } else {
        let v = cp - 0x10000;
        Some(vec![
            (0xD800 + (v >> 10)) as u16,
            (0xDC00 + (v & 0x3FF)) as u16,
        ])
    }
}

struct Delim {
    ch: u16,
    src_start: usize,
    orig: i32,
    count: i32,
    can_open: bool,
    can_close: bool,
    barrier: bool,
    active: bool,
}

enum Node {
    Text(Vec<u16>),
    Delim(Delim),
    Atom { text: Vec<u16>, spans: Vec<Span> },
}

struct Pairing {
    opener: usize,
    closer: usize,
    kind: SpanKind,
}

struct InlineScan<'a> {
    src: &'a [u16],
    start: usize,
    end: usize,
    pictures: &'a BTreeMap<usize, Picture>,
    links: bool,
    nodes: Vec<Node>,
    pairs: Vec<Pairing>,
    pending: Vec<u16>,
}

impl<'a> InlineScan<'a> {
    fn new(
        src: &'a [u16],
        start: usize,
        end: usize,
        pictures: &'a BTreeMap<usize, Picture>,
        links: bool,
    ) -> Self {
        InlineScan {
            src,
            start,
            end,
            pictures,
            links,
            nodes: Vec::new(),
            pairs: Vec::new(),
            pending: Vec::new(),
        }
    }

    fn run(&mut self) {
        self.scan();
        self.pair_emphasis();
    }

    fn leftovers(&self) -> Vec<Leftover> {
        let delims: Vec<(usize, &Delim)> = self
            .nodes
            .iter()
            .enumerate()
            .filter_map(|(idx, n)| match n {
                Node::Delim(d) => Some((idx, d)),
                _ => None,
            })
            .collect();
        let mut out = Vec::new();
        for (i, (_, d)) in delims.iter().enumerate() {
            if d.count <= 0 {
                continue;
            }
            let walled = delims[i + 1..]
                .iter()
                .any(|(_, o)| o.barrier && o.ch == d.ch);
            out.push(Leftover {
                offset: d.src_start,
                mark: d.ch,
                count: d.count,
                orig: d.orig,
                open: d.active && d.can_open && !walled,
            });
        }
        out
    }

    fn write_to(&self, out: &mut Vec<u16>, spans: &mut Vec<Span>) {
        let mut first = vec![0usize; self.nodes.len()];
        let mut last = vec![0usize; self.nodes.len()];
        for (i, node) in self.nodes.iter().enumerate() {
            first[i] = out.len();
            match node {
                Node::Text(t) => out.extend_from_slice(t),
                Node::Delim(d) => {
                    for _ in 0..d.count.max(0) {
                        out.push(d.ch);
                    }
                }
                Node::Atom { text, spans: inner } => {
                    let at = out.len() as i32;
                    out.extend_from_slice(text);
                    for s in inner {
                        spans.push(Span {
                            start: at + s.start,
                            end: at + s.end,
                            kind: s.kind.clone(),
                        });
                    }
                }
            }
            last[i] = out.len();
        }
        for p in &self.pairs {
            spans.push(Span {
                start: last[p.opener] as i32,
                end: first[p.closer] as i32,
                kind: p.kind.clone(),
            });
        }
    }

    fn flush(&mut self) {
        if self.pending.is_empty() {
            return;
        }
        self.nodes
            .push(Node::Text(core::mem::take(&mut self.pending)));
    }

    fn atom(&mut self, text: Vec<u16>, spans: Vec<Span>) {
        self.flush();
        self.nodes.push(Node::Atom { text, spans });
    }

    #[inline]
    fn picture_at(&self, i: usize) -> Option<&Picture> {
        if self.pictures.is_empty() {
            None
        } else {
            self.pictures.get(&i)
        }
    }

    fn scan(&mut self) {
        let mut i = self.start;
        while i < self.end {
            let c = self.src[i];
            if let Some(picture) = self.picture_at(i) {
                self.atom(
                    vec![PLACEHOLDER],
                    vec![Span {
                        start: 0,
                        end: 1,
                        kind: SpanKind::Picture(picture.clone()),
                    }],
                );
                i += 1;
            } else if c == 0x5C
                && i + 1 < self.end
                && is_ascii_punct(self.src[i + 1])
                && self.picture_at(i + 1).is_none()
            {
                self.pending.push(self.src[i + 1]);
                i += 2;
            } else if c == 0x60 {
                i = self.code_span(i);
            } else if c == 0x26 {
                i = self.entity(i);
            } else if c == 0x3C && self.links {
                i = self.autolink(i);
            } else if c == 0x5B && self.links {
                i = self.link(i);
            } else if c == 0x68 && self.links && self.is_bare_url_start(i) {
                i = self.bare_url(i);
            } else if c == 0x2A || c == 0x5F || c == 0x7E {
                i = self.delimiter_run(i);
            } else {
                self.pending.push(c);
                i += 1;
            }
        }
        self.flush();
    }

    fn code_span(&mut self, at: usize) -> usize {
        let mut open = at;
        while open < self.end && self.src[open] == 0x60 {
            open += 1;
        }
        let length = open - at;
        let mut j = open;
        while j < self.end {
            if self.src[j] != 0x60 {
                j += 1;
                continue;
            }
            let mut run = j;
            while run < self.end && self.src[run] == 0x60 {
                run += 1;
            }
            if run - j == length {
                let mut code = self.src[open..j].to_vec();
                if code.len() >= 2
                    && code.first() == Some(&0x20)
                    && code.last() == Some(&0x20)
                    && code.iter().any(|&c| c != 0x20)
                {
                    code = code[1..code.len() - 1].to_vec();
                }
                let mut spans = vec![Span {
                    start: 0,
                    end: code.len() as i32,
                    kind: SpanKind::Code,
                }];
                if looks_like_chat_file(&code) {
                    let (path, line) = strip_line_suffix(&code);
                    spans.push(Span {
                        start: 0,
                        end: code.len() as i32,
                        kind: SpanKind::PathCandidate { path, line },
                    });
                }
                self.atom(code, spans);
                return run;
            }
            j = run;
        }
        self.pending.extend_from_slice(&self.src[at..open]);
        open
    }

    fn entity(&mut self, at: usize) -> usize {
        let semi = match index_of_char_from(self.src, 0x3B, at + 1) {
            Some(s) if s < self.end && s - at <= 33 => s,
            _ => {
                self.pending.push(0x26);
                return at + 1;
            }
        };
        let name = &self.src[at + 1..semi];
        if let Some(decoded) = decode_entity(name) {
            self.pending.extend_from_slice(&decoded);
            semi + 1
        } else {
            self.pending.push(0x26);
            at + 1
        }
    }

    fn autolink(&mut self, at: usize) -> usize {
        let close = match index_of_char_from(self.src, 0x3E, at + 1) {
            Some(c) if c < self.end => c,
            _ => {
                self.pending.push(0x3C);
                return at + 1;
            }
        };
        let url = &self.src[at + 1..close];
        let scheme = if starts_with_str(url, "https://") {
            8
        } else if starts_with_str(url, "http://") {
            7
        } else {
            0
        };
        if scheme == 0 || url.len() == scheme || url.iter().any(|&c| is_ws(c) || c == 0x3C) {
            self.pending.push(0x3C);
            return at + 1;
        }
        self.atom(
            url.to_vec(),
            vec![Span {
                start: 0,
                end: url.len() as i32,
                kind: SpanKind::Link(url.to_vec()),
            }],
        );
        close + 1
    }

    fn is_bare_url_start(&self, at: usize) -> bool {
        let scheme = if starts_with_str(&self.src[at..], "http://") {
            7
        } else if starts_with_str(&self.src[at..], "https://") {
            8
        } else {
            return false;
        };
        if at > self.start && is_letter_digit(self.src[at - 1]) {
            return false;
        }
        at + scheme < self.end && !is_ws(self.src[at + scheme])
    }

    fn bare_url(&mut self, at: usize) -> usize {
        let mut j = at;
        let mut depth: i32 = 0;
        while j < self.end {
            let c = self.src[j];
            if is_ws(c)
                || matches!(c, 0x3C | 0x3E | 0x5B | 0x5D | 0x60)
                || self.picture_at(j).is_some()
            {
                break;
            }
            if c == 0x28 {
                depth += 1;
            } else if c == 0x29 {
                if depth == 0 {
                    break;
                }
                depth -= 1;
            }
            j += 1;
        }
        while j > at
            && matches!(
                self.src[j - 1],
                0x2E | 0x2C | 0x3B | 0x3A | 0x21 | 0x3F | 0x27 | 0x22 | 0x2A | 0x5F | 0x7E
            )
        {
            j -= 1;
        }
        while j > at && self.src[j - 1] == 0x28 {
            j -= 1;
        }
        let scheme = if starts_with_str(&self.src[at..], "https://") {
            8
        } else {
            7
        };
        if j - at <= scheme {
            self.pending.push(self.src[at]);
            return at + 1;
        }
        let url = self.src[at..j].to_vec();
        self.atom(
            url.clone(),
            vec![Span {
                start: 0,
                end: url.len() as i32,
                kind: SpanKind::Link(url),
            }],
        );
        j
    }

    fn link(&mut self, at: usize) -> usize {
        let close = self.matching_bracket(at);
        if close < 0 || close as usize + 1 >= self.end || self.src[close as usize + 1] != 0x28 {
            self.pending.push(0x5B);
            return at + 1;
        }
        let close = close as usize;
        let target = match self.link_target(close + 2) {
            Some((url, end)) if !url.is_empty() => (url, end),
            _ => {
                self.pending.push(0x5B);
                return at + 1;
            }
        };
        let mut text = Vec::new();
        let mut inner = Vec::new();
        {
            let mut label = InlineScan::new(self.src, at + 1, close, self.pictures, false);
            label.run();
            label.write_to(&mut text, &mut inner);
        }
        if text.is_empty() {
            self.pending.push(0x5B);
            return at + 1;
        }
        let mut spans = Vec::with_capacity(inner.len() + 1);
        spans.push(Span {
            start: 0,
            end: text.len() as i32,
            kind: SpanKind::Link(target.0),
        });
        spans.extend(inner);
        self.atom(text, spans);
        target.1
    }

    fn matching_bracket(&self, open: usize) -> isize {
        let mut depth: i32 = 0;
        let mut j = open;
        while j < self.end {
            match self.src[j] {
                0x5C => j += 1,
                0x60 => {
                    let mut run = j;
                    while run < self.end && self.src[run] == 0x60 {
                        run += 1;
                    }
                    let mut k = run;
                    let mut closed: isize = -1;
                    while k < self.end {
                        if self.src[k] != 0x60 {
                            k += 1;
                            continue;
                        }
                        let mut r = k;
                        while r < self.end && self.src[r] == 0x60 {
                            r += 1;
                        }
                        if r - k == run - j {
                            closed = r as isize;
                            break;
                        }
                        k = r;
                    }
                    j = if closed >= 0 {
                        closed as usize - 1
                    } else {
                        run - 1
                    };
                }
                0x5B => depth += 1,
                0x5D => {
                    depth -= 1;
                    if depth == 0 {
                        return j as isize;
                    }
                }
                _ => {}
            }
            j += 1;
        }
        -1
    }

    fn link_target(&self, from: usize) -> Option<(Vec<u16>, usize)> {
        let mut j = from;
        while j < self.end && (self.src[j] == 0x20 || self.src[j] == 0x09) {
            j += 1;
        }
        let mut url: Vec<u16> = Vec::new();
        if j < self.end && self.src[j] == 0x3C {
            j += 1;
            while j < self.end && self.src[j] != 0x3E {
                if self.src[j] == 0x3C || self.src[j] == 0x0A {
                    return None;
                }
                if self.src[j] == 0x5C && j + 1 < self.end && is_ascii_punct(self.src[j + 1]) {
                    j += 1;
                }
                url.push(self.src[j]);
                j += 1;
            }
            if j >= self.end {
                return None;
            }
            j += 1;
        } else {
            let mut depth: i32 = 0;
            while j < self.end {
                let c = self.src[j];
                if c == 0x20 || c == 0x09 || c < 0x20 {
                    break;
                }
                if c == 0x5C && j + 1 < self.end && is_ascii_punct(self.src[j + 1]) {
                    url.push(self.src[j + 1]);
                    j += 2;
                    continue;
                }
                if c == 0x28 {
                    depth += 1;
                } else if c == 0x29 {
                    if depth == 0 {
                        break;
                    }
                    depth -= 1;
                }
                url.push(c);
                j += 1;
            }
            if depth != 0 {
                return None;
            }
        }
        while j < self.end && (self.src[j] == 0x20 || self.src[j] == 0x09) {
            j += 1;
        }
        if j < self.end && matches!(self.src[j], 0x22 | 0x27 | 0x28) {
            let closer = if self.src[j] == 0x28 {
                0x29
            } else {
                self.src[j]
            };
            let mut k = j + 1;
            while k < self.end && self.src[k] != closer {
                if self.src[k] == 0x5C {
                    k += 1;
                }
                k += 1;
            }
            if k >= self.end {
                return None;
            }
            j = k + 1;
            while j < self.end && (self.src[j] == 0x20 || self.src[j] == 0x09) {
                j += 1;
            }
        }
        if j >= self.end || self.src[j] != 0x29 {
            return None;
        }
        Some((url, j + 1))
    }

    fn delimiter_run(&mut self, at: usize) -> usize {
        let ch = self.src[at];
        let mut stop = at;
        while stop < self.end && self.src[stop] == ch {
            stop += 1;
        }
        let count = stop - at;
        if ch == 0x7E && count != 2 {
            self.pending.extend_from_slice(&self.src[at..stop]);
            return stop;
        }
        let before_ws = at == 0 || self.is_whitespace(at - 1);
        let after_ws = stop >= self.src.len() || self.is_whitespace(stop);
        let before_punct = at > 0 && self.is_punctuation(at - 1);
        let after_punct = stop < self.src.len() && self.is_punctuation(stop);
        let left = !after_ws && (!after_punct || before_ws || before_punct);
        let right = !before_ws && (!before_punct || after_ws || after_punct);
        let mut can_open;
        let mut can_close;
        let mut barrier = false;
        if ch == 0x5F {
            can_open = left && (!right || before_punct);
            can_close = right && (!left || after_punct);
            if at >= 2 && self.src[at - 1] == 0x2E && self.is_ascii_word(at - 2) {
                can_open = false;
                barrier = true;
            }
            if stop + 1 < self.src.len() && self.src[stop] == 0x2E && self.is_ascii_word(stop + 1) {
                can_close = false;
                barrier = true;
            }
        } else {
            can_open = left;
            can_close = right;
        }
        if at > 0 && stop < self.src.len() && self.is_ascii_word(at - 1) && self.is_ascii_word(stop)
        {
            can_open = false;
            can_close = false;
        }
        self.flush();
        self.nodes.push(Node::Delim(Delim {
            ch,
            src_start: at,
            orig: count as i32,
            count: count as i32,
            can_open,
            can_close,
            barrier,
            active: true,
        }));
        stop
    }

    fn pair_emphasis(&mut self) {
        // Key: (marker char among * _ ~, can_open, orig % 3) -> 18 fixed slots (no map allocation).
        let mut bottom = [-1isize; 18];
        let mut ci = 0usize;
        while ci < self.nodes.len() {
            let (
                closer_ch,
                closer_can_open,
                closer_can_close,
                closer_orig,
                closer_count,
                closer_active,
            ) = match &self.nodes[ci] {
                Node::Delim(d) => (d.ch, d.can_open, d.can_close, d.orig, d.count, d.active),
                _ => {
                    ci += 1;
                    continue;
                }
            };
            if !closer_active || !closer_can_close || closer_count == 0 {
                ci += 1;
                continue;
            }
            let marker_slot = match closer_ch {
                0x2A => 0usize,
                0x5F => 1,
                _ => 2,
            };
            let key = marker_slot * 6
                + if closer_can_open { 3 } else { 0 }
                + (closer_orig.rem_euclid(3)) as usize;
            let floor = bottom[key];
            let mut oi = ci as isize - 1;
            let mut found: isize = -1;
            while oi > floor {
                if let Some(Node::Delim(o)) = self.nodes.get(oi as usize) {
                    if o.barrier && o.ch == closer_ch {
                        break;
                    }
                    if o.active && o.ch == closer_ch && o.can_open && o.count > 0 {
                        let odd = (closer_can_open || o.can_close)
                            && (o.orig + closer_orig) % 3 == 0
                            && !(o.orig % 3 == 0 && closer_orig % 3 == 0);
                        if !odd {
                            found = oi;
                            break;
                        }
                    }
                }
                oi -= 1;
            }
            if found < 0 {
                bottom[key] = ci as isize - 1;
                if let Node::Delim(d) = &mut self.nodes[ci] {
                    if !closer_can_open {
                        d.active = false;
                    }
                }
                ci += 1;
                continue;
            }
            let found = found as usize;
            let opener_count = match &self.nodes[found] {
                Node::Delim(o) => o.count,
                _ => 0,
            };
            let use_n = if closer_ch == 0x7E || (opener_count >= 2 && closer_count >= 2) {
                2
            } else {
                1
            };
            let kind = if closer_ch == 0x7E {
                SpanKind::Strike
            } else if use_n == 2 {
                SpanKind::Bold
            } else {
                SpanKind::Italic
            };
            self.pairs.push(Pairing {
                opener: found,
                closer: ci,
                kind,
            });
            if let Node::Delim(o) = &mut self.nodes[found] {
                o.count -= use_n;
            }
            if let Node::Delim(c) = &mut self.nodes[ci] {
                c.count -= use_n;
            }
            for node in self.nodes.iter_mut().take(ci).skip(found + 1) {
                if let Node::Delim(d) = node {
                    d.active = false;
                }
            }
            let now_zero = matches!(&self.nodes[ci], Node::Delim(d) if d.count == 0);
            if now_zero {
                ci += 1;
            }
        }
    }

    fn is_whitespace(&self, i: usize) -> bool {
        self.picture_at(i).is_none() && is_ws(self.src[i])
    }

    fn is_punctuation(&self, i: usize) -> bool {
        self.picture_at(i).is_none() && is_punct(self.src[i])
    }

    fn is_ascii_word(&self, i: usize) -> bool {
        if self.picture_at(i).is_some() {
            return true;
        }
        let c = self.src[i];
        c < 128 && is_letter_digit(c)
    }
}

fn without_break_mark(line: &[u16]) -> &[u16] {
    let mut end = line.len();
    while end > 0 && (line[end - 1] == 0x20 || line[end - 1] == 0x09) {
        end -= 1;
    }
    let spaces = &line[..end];
    let mut slashes = 0usize;
    while slashes < spaces.len() && spaces[spaces.len() - 1 - slashes] == 0x5C {
        slashes += 1;
    }
    if slashes % 2 == 1 && spaces.len() == line.len() {
        &spaces[..spaces.len() - 1]
    } else {
        spaces
    }
}

fn parse_line(src: &[u16], out: &mut Vec<u16>, spans: &mut Vec<Span>) {
    // Plain prose (no inline mark, entity, escape, label, code, URL or picture) needs no scanner
    // nodes, allocations or span sorting: it is copied straight into the output.
    if !src
        .iter()
        .any(|&c| matches!(c, 0x5C | 0x60 | 0x26 | 0x3C | 0x5B | 0x2A | 0x5F | 0x7E))
        && !contains_str(src, "http://")
        && !contains_str(src, "https://")
    {
        out.extend_from_slice(src);
        return;
    }
    let mut masked: Option<Vec<u16>> = None;
    let mut pictures: BTreeMap<usize, Picture> = BTreeMap::new();
    if contains_str(src, "![") {
        let parts = scan_pictures(src);
        if parts.iter().any(|p| p.picture.is_some()) {
            let mut text = Vec::new();
            for part in parts {
                if let Some(picture) = part.picture {
                    pictures.insert(text.len(), picture);
                    text.push(PLACEHOLDER);
                } else if let Some(t) = part.text {
                    text.extend_from_slice(&t);
                }
            }
            masked = Some(text);
        }
    }
    let masked = masked.as_deref().unwrap_or(src);
    let mut scan = InlineScan::new(masked, 0, masked.len(), &pictures, true);
    scan.run();
    scan.write_to(out, spans);
}

pub fn parse_inlines(source: &[u16]) -> Inlines {
    if source.is_empty() {
        return Inlines::empty();
    }
    let mut out = Vec::with_capacity(source.len());
    let mut spans: Vec<Span> = Vec::new();
    let mut pos = 0usize;
    let mut first_line = true;
    loop {
        if !first_line {
            out.push(NL);
        }
        let end = index_of_char_from(source, NL, pos).unwrap_or(source.len());
        let is_last = end == source.len();
        let raw = &source[pos..end];
        let line = if is_last {
            raw
        } else {
            without_break_mark(raw)
        };
        parse_line(line, &mut out, &mut spans);
        if is_last {
            break;
        }
        pos = end + 1;
        first_line = false;
    }
    if spans.len() > 1 {
        spans.sort_by(|a, b| a.start.cmp(&b.start).then(b.end.cmp(&a.end)));
    }
    Inlines { text: out, spans }
}

fn leftovers(line: &[u16]) -> Vec<Leftover> {
    let pictures = BTreeMap::new();
    let mut scan = InlineScan::new(line, 0, line.len(), &pictures, true);
    scan.run();
    scan.leftovers()
}

// Expose the fields UnfinishedTail needs without making the scanner public.
pub struct LeftoverView {
    pub offset: usize,
    pub mark: u16,
    pub count: i32,
    pub orig: i32,
    pub open: bool,
}

pub fn leftover_views(line: &[u16]) -> Vec<LeftoverView> {
    leftovers(line)
        .into_iter()
        .map(|l| LeftoverView {
            offset: l.offset,
            mark: l.mark,
            count: l.count,
            orig: l.orig,
            open: l.open,
        })
        .collect()
}

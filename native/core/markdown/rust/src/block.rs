use alloc::vec;
use alloc::vec::Vec;

use crate::inline::parse_inlines;
use crate::model::*;
use crate::picture::{only as picture_only, without_unfinished};
use crate::text::*;
use crate::unfinished::{close_last, in_open_fence_lines};

// -- line sources ---------------------------------------------------------------------------------------------

trait ParseLines {
    fn size(&self) -> usize;
    fn line(&self, i: usize) -> &[u16];
    fn raw_line(&self, i: usize) -> &[u16];
    fn start(&self, i: usize) -> usize;
    fn end(&self, i: usize) -> usize;
    fn is_last(&self, i: usize) -> bool {
        i == self.size() - 1
    }
}

struct SourceLines<'a> {
    raw: &'a [u16],
    // Only lines changed by streaming drawing or HTML-comment blanking are owned; ordinary lines
    // borrow their range of `raw`, so a parse does not allocate one Vec per line twice.
    overrides: Vec<Option<Vec<u16>>>,
    starts: Vec<usize>,
    ends: Vec<usize>,
}

impl<'a> SourceLines<'a> {
    fn new(raw: &'a [u16], streaming: bool) -> Self {
        let mut starts = vec![0usize];
        for (i, &c) in raw.iter().enumerate() {
            if c == NL {
                starts.push(i + 1);
            }
        }
        let mut ends = Vec::with_capacity(starts.len());
        for i in 0..starts.len() {
            ends.push(if i + 1 < starts.len() {
                starts[i + 1] - 1
            } else {
                raw.len()
            });
        }
        let overrides = vec![None; starts.len()];
        let mut source = SourceLines {
            raw,
            overrides,
            starts,
            ends,
        };
        if streaming && !source.starts.is_empty() {
            let last = source.starts.len() - 1;
            let drawn = {
                let line = source.line(last);
                let previous = if last > 0 {
                    Some(source.line(last - 1))
                } else {
                    None
                };
                let earlier: Vec<&[u16]> = (0..last).map(|k| source.line(k)).collect();
                close_last(previous, line, || in_open_fence_lines(&earlier, line))
            };
            if drawn.as_slice() != source.line(last) {
                source.overrides[last] = Some(drawn);
            }
        }
        if contains_str(raw, "<!--") {
            let mut all: Vec<Vec<u16>> = (0..source.starts.len())
                .map(|i| source.line(i).to_vec())
                .collect();
            blank_comments(&mut all);
            for (i, line) in all.into_iter().enumerate() {
                source.overrides[i] = Some(line);
            }
        }
        source
    }

    fn content_end(&self, i: usize) -> usize {
        let start = self.starts[i];
        let mut end = self.ends[i];
        let last = i + 1 == self.starts.len();
        if !last && end > start && self.raw[end - 1] == 0x0D {
            end -= 1;
        }
        end
    }
}

impl ParseLines for SourceLines<'_> {
    fn size(&self) -> usize {
        self.starts.len()
    }
    fn line(&self, i: usize) -> &[u16] {
        if let Some(line) = &self.overrides[i] {
            line
        } else {
            &self.raw[self.starts[i]..self.content_end(i)]
        }
    }
    fn raw_line(&self, i: usize) -> &[u16] {
        &self.raw[self.starts[i]..self.ends[i]]
    }
    fn start(&self, i: usize) -> usize {
        self.starts[i]
    }
    fn end(&self, i: usize) -> usize {
        self.ends[i]
    }
}

struct SubLines<'a> {
    parent: &'a dyn ParseLines,
    index: Vec<usize>,
    cut: Vec<usize>,
}

impl<'a> SubLines<'a> {
    fn new(parent: &'a dyn ParseLines, index: Vec<usize>, cut: Vec<usize>) -> Self {
        SubLines { parent, index, cut }
    }
}

impl ParseLines for SubLines<'_> {
    fn size(&self) -> usize {
        self.index.len()
    }
    fn line(&self, i: usize) -> &[u16] {
        drop_first(self.parent.line(self.index[i]), self.cut[i])
    }
    fn raw_line(&self, i: usize) -> &[u16] {
        drop_first(self.parent.raw_line(self.index[i]), self.cut[i])
    }
    fn start(&self, i: usize) -> usize {
        let p = self.parent.start(self.index[i]);
        self.parent.end(self.index[i]).min(p + self.cut[i])
    }
    fn end(&self, i: usize) -> usize {
        self.parent.end(self.index[i])
    }
    fn is_last(&self, i: usize) -> bool {
        self.parent.is_last(self.index[i])
    }
}

// -- scanners and regex equivalents ---------------------------------------------------------------------------

fn has_line_terminator(c: u16) -> bool {
    matches!(c, 0x0A | 0x0D | 0x2028 | 0x2029)
}

/// `^( {0,3})(`{3,}|~{3,})(DOT*)$END`
fn fence_pattern(line: &[u16]) -> Option<(usize, Vec<u16>, Vec<u16>)> {
    let mut i = 0usize;
    while i < line.len() && i < 3 && line[i] == 0x20 {
        i += 1;
    }
    let marker_ch = *line.get(i)?;
    if marker_ch != 0x60 && marker_ch != 0x7E {
        return None;
    }
    let start = i;
    while i < line.len() && line[i] == marker_ch {
        i += 1;
    }
    if i - start < 3 {
        return None;
    }
    let rest = &line[i..];
    if rest.iter().any(|&c| has_line_terminator(c)) {
        return None;
    }
    Some((
        start,
        line[start..start + (i - start)].to_vec(),
        rest.to_vec(),
    ))
}

fn closing_fence(line: &[u16], marker_ch: u16, min_len: usize) -> bool {
    let mut i = 0usize;
    while i < line.len() && i < 3 && line[i] == 0x20 {
        i += 1;
    }
    let start = i;
    while i < line.len() && line[i] == marker_ch {
        i += 1;
    }
    if i - start < min_len {
        return false;
    }
    while i < line.len() {
        if line[i] != 0x20 && line[i] != 0x09 {
            return false;
        }
        i += 1;
    }
    true
}

/// `(#{1,6})\s+(DOT*)` matchEntire
fn heading_whole(line: &[u16]) -> Option<(i32, Vec<u16>)> {
    let mut hashes = 0usize;
    while hashes < line.len() && line[hashes] == 0x23 {
        hashes += 1;
    }
    if hashes == 0 || hashes > 6 || hashes >= line.len() || !is_java_regex_ws(line[hashes]) {
        return None;
    }
    let mut i = hashes;
    while i < line.len() && is_java_regex_ws(line[i]) {
        i += 1;
    }
    let rest = &line[i..];
    if rest.iter().any(|&c| has_line_terminator(c)) {
        return None;
    }
    Some((hashes as i32, rest.to_vec()))
}

/// `\s*(-{3,}|\*{3,}|_{3,})\s*` matchEntire
fn rule_whole(line: &[u16]) -> bool {
    let mut i = 0usize;
    while i < line.len() && is_java_regex_ws(line[i]) {
        i += 1;
    }
    let c = match line.get(i) {
        Some(&c) if c == 0x2D || c == 0x2A || c == 0x5F => c,
        _ => return false,
    };
    let start = i;
    while i < line.len() && line[i] == c {
        i += 1;
    }
    if i - start < 3 {
        return false;
    }
    while i < line.len() && is_java_regex_ws(line[i]) {
        i += 1;
    }
    i == line.len()
}

/// `^ {0,3}(=+|-{2,})[ \t]*$` matchEntire; returns the marker character.
fn setext_whole(line: &[u16]) -> Option<u16> {
    let mut i = 0usize;
    while i < line.len() && i < 3 && line[i] == 0x20 {
        i += 1;
    }
    let c = *line.get(i)?;
    if c != 0x3D && c != 0x2D {
        return None;
    }
    let start = i;
    while i < line.len() && line[i] == c {
        i += 1;
    }
    let run = i - start;
    if (c == 0x3D && run < 1) || (c == 0x2D && run < 2) {
        return None;
    }
    while i < line.len() && (line[i] == 0x20 || line[i] == 0x09) {
        i += 1;
    }
    if i == line.len() {
        Some(c)
    } else {
        None
    }
}

struct MarkerMatch {
    indent: usize,
    content: usize,
    number: Option<i32>,
}

/// `^(\s*)[-*+]\s+`
fn bullet_find(line: &[u16]) -> Option<MarkerMatch> {
    let mut i = 0usize;
    while i < line.len() && is_java_regex_ws(line[i]) {
        i += 1;
    }
    let indent = i;
    let c = *line.get(i)?;
    if c != 0x2D && c != 0x2A && c != 0x2B {
        return None;
    }
    i += 1;
    let ws_start = i;
    while i < line.len() && is_java_regex_ws(line[i]) {
        i += 1;
    }
    if i == ws_start {
        return None;
    }
    Some(MarkerMatch {
        indent,
        content: i,
        number: None,
    })
}

/// `^(\s*)(\d{1,9})[.)]\s+`
fn ordered_find(line: &[u16]) -> Option<MarkerMatch> {
    let mut i = 0usize;
    while i < line.len() && is_java_regex_ws(line[i]) {
        i += 1;
    }
    let indent = i;
    let dstart = i;
    while i < line.len() && (0x30..=0x39).contains(&line[i]) {
        i += 1;
    }
    let digits = i - dstart;
    if digits == 0 || digits > 9 || i >= line.len() {
        return None;
    }
    if line[i] != 0x2E && line[i] != 0x29 {
        return None;
    }
    let number = parse_digits(&line[dstart..i], 10)?;
    i += 1;
    let ws_start = i;
    while i < line.len() && is_java_regex_ws(line[i]) {
        i += 1;
    }
    if i == ws_start {
        return None;
    }
    Some(MarkerMatch {
        indent,
        content: i,
        number: Some(number),
    })
}

fn marker_find(line: &[u16], is_ordered: bool) -> Option<MarkerMatch> {
    if is_ordered {
        ordered_find(line)
    } else {
        bullet_find(line)
    }
}

/// `^\s*>\s?` find; returns match length.
fn quote_mark_find(line: &[u16]) -> Option<usize> {
    let mut i = 0usize;
    while i < line.len() && is_java_regex_ws(line[i]) {
        i += 1;
    }
    if i >= line.len() || line[i] != 0x3E {
        return None;
    }
    i += 1;
    if i < line.len() && is_java_regex_ws(line[i]) {
        i += 1;
    }
    Some(i)
}

/// `^\[([ xX])\](?:[ \t]+|$)` find on a line; returns (checked, match length).
fn task_box_find(line: &[u16]) -> Option<(bool, usize)> {
    if line.len() < 3 || line[0] != 0x5B || line[2] != 0x5D {
        return None;
    }
    let c = line[1];
    if c != 0x20 && c != 0x78 && c != 0x58 {
        return None;
    }
    let checked = c != 0x20;
    if line.len() == 3 {
        return Some((checked, 3));
    }
    // `$` (not MULTILINE) also matches just before a final line terminator, leaving it unconsumed.
    if line.len() == 4 && matches!(line[3], 0x0D | 0x85 | 0x2028 | 0x2029) {
        return Some((checked, 3));
    }
    if line[3] != 0x20 && line[3] != 0x09 {
        return None;
    }
    let mut i = 3;
    while i < line.len() && (line[i] == 0x20 || line[i] == 0x09) {
        i += 1;
    }
    Some((checked, i))
}

fn comment_start(line: &[u16]) -> bool {
    let mut spaces = 0usize;
    while spaces < line.len() && line[spaces] == 0x20 {
        spaces += 1;
    }
    spaces <= 3 && starts_with_str(&line[spaces..], "<!--")
}

fn blank_comments(lines: &mut [Vec<u16>]) {
    if !lines.iter().any(|l| contains_str(l, "<!--")) {
        return;
    }
    let mut fence: Option<Vec<u16>> = None;
    let mut in_comment = false;
    for line in lines.iter_mut() {
        if in_comment {
            if contains_str(line, "-->") {
                in_comment = false;
            }
            line.clear();
            continue;
        }
        let m = fence_pattern(line);
        let open = fence.clone();
        if let Some(o) = open {
            if let Some((_, marker, rest)) = &m {
                if marker[0] == o[0] && marker.len() >= o.len() && is_blank(rest) {
                    fence = None;
                }
            }
        } else if let Some((_, marker, _)) = m {
            fence = Some(marker);
        } else if comment_start(line) {
            if let Some(idx) = find_from(line, &u16s("<!--"), 0) {
                in_comment = !contains_str(&line[idx + 4..], "-->");
                line.clear();
            }
        }
    }
}

fn trim_cells(line: &[u16]) -> Vec<u16> {
    trim(line).to_vec()
}

fn table_cells(line: &[u16]) -> Vec<Vec<u16>> {
    let trimmed = trim(line);
    if !trimmed.contains(&0x7C) {
        return Vec::new();
    }
    let mut cells: Vec<Vec<u16>> = Vec::new();
    let mut cell: Vec<u16> = Vec::new();
    let mut at = if trimmed.first() == Some(&0x7C) { 1 } else { 0 };
    let mut ended_with_separator = false;
    while at < trimmed.len() {
        let c = trimmed[at];
        if c == 0x5C && at + 1 < trimmed.len() {
            let next = trimmed[at + 1];
            if next == 0x7C {
                cell.push(0x7C);
                at += 2;
                ended_with_separator = false;
                continue;
            }
            if next == 0x5C {
                cell.push(0x5C);
                cell.push(0x5C);
                at += 2;
                ended_with_separator = false;
                continue;
            }
        }
        if c == 0x7C {
            cells.push(trim_cells(&cell));
            cell.clear();
            ended_with_separator = true;
        } else {
            cell.push(c);
            ended_with_separator = false;
        }
        at += 1;
    }
    if !ended_with_separator {
        cells.push(trim_cells(&cell));
    }
    cells
}

fn delimiter_cell(cell: &[u16]) -> bool {
    let mut i = 0usize;
    if cell.get(i) == Some(&0x3A) {
        i += 1;
    }
    let start = i;
    while i < cell.len() && cell[i] == 0x2D {
        i += 1;
    }
    if i == start {
        return false;
    }
    if cell.get(i) == Some(&0x3A) {
        i += 1;
    }
    i == cell.len()
}

fn table_is_delimiter(line: &[u16]) -> bool {
    let cells = table_cells(line);
    !cells.is_empty() && cells.iter().all(|c| delimiter_cell(c))
}

fn table_align(cell: &[u16]) -> Align {
    let start = cell.first() == Some(&0x3A);
    let end = cell.last() == Some(&0x3A);
    if start && end {
        Align::Center
    } else if end {
        Align::End
    } else if start {
        Align::Start
    } else {
        Align::None
    }
}

fn continues_table(line: &[u16]) -> bool {
    let cells = table_cells(line);
    if cells.is_empty() || (cells.len() == 1 && cells[0].is_empty()) {
        return false;
    }
    if fence_pattern(line).is_some() || heading_whole(line).is_some() || rule_whole(line) {
        return false;
    }
    !trim_start(line).starts_with(&[0x3E])
}

// -- agent blocks ---------------------------------------------------------------------------------------------

fn agent_type_of(lang: Option<&[u16]>) -> Option<AgentBlockType> {
    let text = trim(lang?);
    let lower: Vec<u16> = text.iter().map(|&c| ascii_lower(c)).collect();
    if eq_ascii_ci(&lower, b"choices") {
        Some(AgentBlockType::Choices)
    } else if eq_ascii_ci(&lower, b"checklist") {
        Some(AgentBlockType::Checklist)
    } else if eq_ascii_ci(&lower, b"command") {
        Some(AgentBlockType::Command)
    } else {
        None
    }
}

fn strip_choice_marker(line: &[u16]) -> Vec<u16> {
    if line.is_empty() {
        return line.to_vec();
    }
    let mut marker_len: Option<usize> = None;
    let c = line[0];
    if c == 0x2D || c == 0x2A || c == 0x2B {
        marker_len = Some(1);
    } else if (0x30..=0x39).contains(&c) {
        let mut i = 0;
        while i < line.len() && (0x30..=0x39).contains(&line[i]) {
            i += 1;
        }
        if i < line.len() && (line[i] == 0x2E || line[i] == 0x29) {
            marker_len = Some(i + 1);
        }
    }
    if let Some(m) = marker_len {
        if m < line.len() && is_java_regex_ws(line[m]) {
            let mut i = m;
            while i < line.len() && is_java_regex_ws(line[i]) {
                i += 1;
            }
            return line[i..].to_vec();
        }
    }
    line.to_vec()
}

fn agent_choices(body: &[u16]) -> Vec<AgentItem> {
    let mut items = Vec::new();
    for raw in split_lines(body) {
        let t = trim(raw);
        let text = strip_choice_marker(t);
        if !text.is_empty() {
            items.push(AgentItem { text, done: None });
        }
    }
    items
}

fn checklist_line_match(line: &[u16]) -> Option<(u16, Vec<u16>)> {
    let mut i = 0usize;
    let b = *line.first()?;
    if (b == 0x2D || b == 0x2A || b == 0x2B) && line.get(1).is_some_and(|&c| is_java_regex_ws(c)) {
        i = 1;
        while i < line.len() && is_java_regex_ws(line[i]) {
            i += 1;
        }
    }
    if i + 2 >= line.len() || line[i] != 0x5B || line[i + 2] != 0x5D {
        return None;
    }
    let box_c = line[i + 1];
    if box_c != 0x20 && box_c != 0x78 && box_c != 0x58 {
        return None;
    }
    let mut j = i + 3;
    while j < line.len() && is_java_regex_ws(line[j]) {
        j += 1;
    }
    let rest = &line[j..];
    if rest.iter().any(|&c| has_line_terminator(c)) {
        return None;
    }
    Some((box_c, trim(rest).to_vec()))
}

fn agent_checklist(body: &[u16]) -> Vec<AgentItem> {
    let mut items = Vec::new();
    for raw in split_lines(body) {
        let line = trim(raw);
        if line.is_empty() {
            continue;
        }
        match checklist_line_match(line) {
            Some((box_c, text)) => items.push(AgentItem {
                text,
                done: Some(box_c != 0x20),
            }),
            None => items.push(AgentItem {
                text: line.to_vec(),
                done: Some(false),
            }),
        }
    }
    items
}

fn agent_commands(body: &[u16]) -> Vec<AgentItem> {
    let mut items = Vec::new();
    for raw in split_lines(body) {
        let line = trim_end(raw).to_vec();
        if !is_blank(&line) {
            items.push(AgentItem {
                text: line,
                done: None,
            });
        }
    }
    items
}

fn agent_parse(kind: AgentBlockType, body: &[u16]) -> Vec<AgentItem> {
    match kind {
        AgentBlockType::Choices => agent_choices(body),
        AgentBlockType::Checklist => agent_checklist(body),
        AgentBlockType::Command => agent_commands(body),
    }
}

// -- block parser ---------------------------------------------------------------------------------------------

struct Parser<'a> {
    src: &'a dyn ParseLines,
    n: usize,
    blocks: Vec<Block>,
    paragraph: Vec<u16>,
    paragraph_first: isize,
    paragraph_last: isize,
}

impl<'a> Parser<'a> {
    fn new(src: &'a dyn ParseLines) -> Self {
        Parser {
            src,
            n: src.size(),
            blocks: Vec::new(),
            paragraph: Vec::new(),
            paragraph_first: -1,
            paragraph_last: -1,
        }
    }

    fn cleanup_line_of(&self, i: usize) -> Vec<u16> {
        let line = self.src.line(i);
        if self.src.is_last(i) {
            without_unfinished(line)
        } else {
            line.to_vec()
        }
    }

    fn flush_paragraph(&mut self) {
        if self.paragraph.is_empty() {
            return;
        }
        let start = self.src.start(self.paragraph_first.max(0) as usize);
        let end = self.src.end(self.paragraph_last.max(0) as usize);
        let inlines = parse_inlines(&self.paragraph);
        self.blocks
            .push(Block::new(start, end, BlockKind::Prose(inlines)));
        self.paragraph.clear();
    }

    fn parse(&mut self, from: usize) {
        let mut i = from;
        while i < self.n {
            let line = self.src.line(i);

            if let Some((indent, marker, rest)) = fence_pattern(line) {
                if !(marker[0] == 0x60 && rest.contains(&0x60)) {
                    self.flush_paragraph();
                    i = self.fence(i, indent, marker, rest);
                    continue;
                }
            }

            if i + 1 < self.n {
                let headers = table_cells(line);
                if !headers.is_empty() {
                    let next = self.src.line(i + 1);
                    if headers.len() == table_cells(next).len() && table_is_delimiter(next) {
                        self.flush_paragraph();
                        i = self.table(i, &headers);
                        continue;
                    }
                }
            }

            if let Some((level, text)) = heading_whole(line) {
                self.flush_paragraph();
                let start = self.src.start(i);
                let end = self.src.end(i);
                self.blocks.push(Block::new(
                    start,
                    end,
                    BlockKind::Heading {
                        level,
                        inlines: parse_inlines(&text),
                    },
                ));
                i += 1;
                continue;
            }

            if !self.paragraph.is_empty() {
                if let Some(ch) = setext_whole(line) {
                    let start = self.src.start(self.paragraph_first.max(0) as usize);
                    let pf = self.paragraph_first.max(0) as usize;
                    let level = if ch == 0x3D { 1 } else { 2 };
                    let pieces: Vec<Vec<u16>> = split_lines(&self.paragraph)
                        .iter()
                        .map(|p| trim_start(p).to_vec())
                        .collect();
                    let text = join_with(&pieces, NL);
                    self.blocks.push(Block::new(
                        start,
                        self.src.end(i),
                        BlockKind::Heading {
                            level,
                            inlines: parse_inlines(&text),
                        },
                    ));
                    let _ = pf;
                    self.paragraph.clear();
                    i += 1;
                    continue;
                }
            }

            if rule_whole(line) {
                self.flush_paragraph();
                let start = self.src.start(i);
                let end = self.src.end(i);
                self.blocks.push(Block::new(start, end, BlockKind::Rule));
                i += 1;
                continue;
            }

            if trim_start(line).starts_with(&[0x3E]) {
                self.flush_paragraph();
                i = self.quote(i);
                continue;
            }

            let bullet = bullet_find(line);
            let ordered = if bullet.is_none() {
                ordered_find(line)
            } else {
                None
            };
            if bullet.is_some() || ordered.is_some() {
                self.flush_paragraph();
                let is_ordered = ordered.is_some();
                i = self.list(i, is_ordered);
                continue;
            }

            if is_blank(line) {
                self.flush_paragraph();
                i += 1;
                continue;
            }

            if let Some(next) = self.picture_group(i) {
                i = next;
                continue;
            }

            let text = self.cleanup_line_of(i);
            if !is_blank(&text) {
                if self.paragraph.is_empty() {
                    self.paragraph_first = i as isize;
                } else {
                    self.paragraph.push(NL);
                }
                self.paragraph.extend_from_slice(&text);
                self.paragraph_last = i as isize;
            }
            i += 1;
        }
        self.flush_paragraph();
    }

    fn fence(&mut self, open: usize, indent: usize, marker: Vec<u16>, rest: Vec<u16>) -> usize {
        let info = trim(&rest);
        let lang: Option<Vec<u16>> = if info.is_empty() {
            None
        } else {
            let mut cut = info.len();
            for (idx, &c) in info.iter().enumerate() {
                if is_java_regex_ws(c) {
                    cut = idx;
                    break;
                }
            }
            Some(info[..cut].to_vec())
        };
        let marker_ch = marker[0];
        let min_len = marker.len();
        let mut code: Vec<Vec<u16>> = Vec::new();
        let mut i = open + 1;
        while i < self.n && !closing_fence(self.src.line(i), marker_ch, min_len) {
            let line = self.src.line(i);
            let mut removed = 0usize;
            while removed < indent && removed < line.len() && line[removed] == 0x20 {
                removed += 1;
            }
            code.push(line[removed..].to_vec());
            i += 1;
        }
        let closed = i < self.n;
        let body_start = open + 1;
        let body_limit = i.min(self.n);
        let mut original: Vec<u16> = Vec::new();
        for k in body_start..body_limit {
            if k > body_start {
                original.push(NL);
            }
            original.extend_from_slice(self.src.raw_line(k));
        }
        if closed && i > body_start {
            original.push(NL);
        }
        let last_line = if closed {
            i
        } else {
            open.max(i.saturating_sub(1))
        };
        let body = join_with(&code, NL);
        let start = self.src.start(open);
        let end = self.src.end(last_line);
        let kind = if closed {
            if let Some(agent_type) = agent_type_of(lang.as_deref()) {
                let items = agent_parse(agent_type, &body);
                BlockKind::AgentBlock {
                    kind: agent_type,
                    items,
                }
            } else {
                BlockKind::Code {
                    info: lang,
                    text: body,
                    copy_text: original,
                    open: false,
                    whole_part: false,
                }
            }
        } else {
            BlockKind::Code {
                info: lang,
                text: body,
                copy_text: original,
                open: true,
                whole_part: false,
            }
        };
        self.blocks.push(Block::new(start, end, kind));
        if closed {
            i + 1
        } else {
            i
        }
    }

    fn table(&mut self, first: usize, headers: &[Vec<u16>]) -> usize {
        let delimiter = table_cells(self.src.line(first + 1));
        let width = headers.len();
        let mut rows: Vec<Vec<Inlines>> = Vec::new();
        let mut i = first + 2;
        while i < self.n && continues_table(self.src.line(i)) {
            let mut cells = table_cells(self.src.line(i));
            cells.truncate(width);
            let mut row: Vec<Inlines> = cells.iter().map(|c| parse_inlines(c)).collect();
            while row.len() < width {
                row.push(Inlines::empty());
            }
            rows.push(row);
            i += 1;
        }
        let start = self.src.start(first);
        let end = self.src.end(i - 1);
        let header: Vec<Inlines> = headers.iter().map(|h| parse_inlines(h)).collect();
        let aligns: Vec<Align> = delimiter.iter().map(|c| table_align(c)).collect();
        self.blocks.push(Block::new(
            start,
            end,
            BlockKind::Table {
                header,
                aligns,
                rows,
            },
        ));
        i
    }

    fn nested(sub: &dyn ParseLines) -> Vec<Block> {
        let mut p = Parser::new(sub);
        p.parse(0);
        p.blocks
    }

    fn quote(&mut self, first: usize) -> usize {
        let mut index: Vec<usize> = Vec::new();
        let mut cut: Vec<usize> = Vec::new();
        let mut i = first;
        while i < self.n && trim_start(self.src.line(i)).starts_with(&[0x3E]) {
            let line = self.src.line(i);
            index.push(i);
            match quote_mark_find(line) {
                Some(c) => cut.push(c),
                None => {
                    // Same guard as the Kotlin parser's non-null assertion, without crashing:
                    // `^\s*>` only sees ASCII whitespace; skip the Unicode prefix and the marker.
                    let ws = line.len() - trim_start(line).len();
                    let mut c = (ws + 1).min(line.len());
                    if c < line.len() && is_java_regex_ws(line[c]) {
                        c += 1;
                    }
                    cut.push(c);
                }
            }
            i += 1;
        }
        let children = {
            let sub = SubLines::new(self.src, index, cut);
            Self::nested(&sub)
        };
        let start = self.src.start(first);
        let end = self.src.end(i - 1);
        self.blocks
            .push(Block::new(start, end, BlockKind::Quote(children)));
        i
    }

    fn indent_of(line: &[u16]) -> usize {
        line.len() - trim_start(line).len()
    }

    fn list(&mut self, first: usize, is_ordered: bool) -> usize {
        let first_line = self.src.line(first);
        let start_number = if is_ordered {
            ordered_find(first_line).and_then(|m| m.number).unwrap_or(1)
        } else {
            1
        };
        let mut count = 0i32;
        let mut i = first;
        let mut list_end = first;
        while i < self.n {
            let line = self.src.line(i);
            let m = match marker_find(line, is_ordered) {
                Some(m) => m,
                None => break,
            };
            let item_indent = m.indent;
            let content = m.content;
            let task = task_box_find(&line[content..]);
            let mut index = vec![i];
            let mut cut = vec![content + task.map(|t| t.1).unwrap_or(0)];
            let mut last = i;
            let mut j = i + 1;
            while j < self.n {
                let lj = self.src.line(j);
                if is_blank(lj) {
                    j += 1;
                    continue;
                }
                let indent = Self::indent_of(lj);
                let is_marker = bullet_find(lj).is_some() || ordered_find(lj).is_some();
                let inside = indent >= item_indent + 2
                    || (indent > item_indent
                        && !is_marker
                        && last + 1 == j
                        && fence_pattern(lj).is_none());
                if !inside {
                    break;
                }
                let mut blank = last + 1;
                while blank < j {
                    index.push(blank);
                    cut.push(0);
                    blank += 1;
                }
                index.push(j);
                cut.push(content.min(indent));
                last = j;
                j += 1;
            }
            let checked = task.map(|(checked, _)| checked);
            let items = {
                let sub = SubLines::new(self.src, index, cut);
                build_item(
                    self.src,
                    &sub,
                    ItemMeta {
                        first_in_list: count == 0,
                        ordered: is_ordered,
                        number: start_number + count,
                        checked,
                    },
                    i,
                    last,
                )
            };
            self.blocks.extend(items);
            count += 1;
            list_end = last + 1;
            let mut k = list_end;
            while k < self.n && is_blank(self.src.line(k)) {
                k += 1;
            }
            if k >= self.n {
                break;
            }
            let next = self.src.line(k);
            if marker_find(next, is_ordered).is_none() || Self::indent_of(next) >= item_indent + 2 {
                break;
            }
            i = k;
        }
        list_end
    }

    fn picture_group(&mut self, first: usize) -> Option<usize> {
        let head = picture_only(&self.cleanup_line_of(first))?;
        let mut pictures = head;
        let mut end = first + 1;
        let mut last = first;
        while end < self.n {
            let mut next = end;
            while next < self.n && is_blank(self.src.line(next)) {
                next += 1;
            }
            let more = if next < self.n {
                picture_only(&self.cleanup_line_of(next))
            } else {
                None
            };
            match more {
                None => break,
                Some(mut p) => {
                    pictures.append(&mut p);
                    last = next;
                    end = next + 1;
                }
            }
        }
        let mut seen: Vec<Vec<u16>> = Vec::new();
        let mut unique: Vec<Picture> = Vec::new();
        for pic in pictures {
            let identity = pic
                .path
                .clone()
                .or_else(|| pic.url.clone())
                .unwrap_or_else(|| pic.target.clone());
            if !seen.contains(&identity) {
                seen.push(identity);
                unique.push(pic);
            }
        }
        self.flush_paragraph();
        let start = self.src.start(first);
        let end_off = self.src.end(last);
        self.blocks
            .push(Block::new(start, end_off, BlockKind::PictureGroup(unique)));
        Some(end)
    }
}

struct ItemMeta {
    first_in_list: bool,
    ordered: bool,
    number: i32,
    checked: Option<bool>,
}

fn build_item(
    outer: &dyn ParseLines,
    sub: &dyn ParseLines,
    meta: ItemMeta,
    first_line: usize,
    last_line: usize,
) -> Vec<Block> {
    let mut inner = Parser::nested(sub);
    let head = if !inner.is_empty() && matches!(inner[0].kind, BlockKind::Prose(_)) {
        let first = inner.remove(0);
        match first.kind {
            BlockKind::Prose(inl) => Some(inl),
            _ => None,
        }
    } else {
        None
    };
    let start = outer.start(first_line);
    let end = outer.end(last_line);
    let own = Block::new(
        start,
        end,
        BlockKind::ListItem {
            ordered: meta.ordered,
            number: if meta.ordered {
                Some(meta.number)
            } else {
                None
            },
            depth: 0,
            first_in_list: meta.first_in_list,
            inlines: head.unwrap_or_else(Inlines::empty),
            children: Vec::new(),
            checked: meta.checked,
        },
    );
    let mut emitted: Vec<Block> = vec![own];
    for b in inner {
        let is_list_item = matches!(b.kind, BlockKind::ListItem { .. });
        if is_list_item {
            let kind = match b.kind {
                BlockKind::ListItem {
                    ordered,
                    number,
                    depth,
                    inlines,
                    children,
                    checked,
                    ..
                } => BlockKind::ListItem {
                    ordered,
                    number,
                    depth: (depth + 1).min(6),
                    first_in_list: false,
                    inlines,
                    children,
                    checked,
                },
                _ => unreachable!(),
            };
            emitted.push(Block::new(b.start as usize, b.end as usize, kind));
        } else if let Some(tail) = emitted.last_mut() {
            if let BlockKind::ListItem { children, .. } = &mut tail.kind {
                children.push(b);
            }
        }
    }
    emitted
}

pub fn parse_document(_part_id: &[u16], text: &[u16], streaming: bool) -> Vec<Block> {
    let source = SourceLines::new(text, streaming);
    let mut parser = Parser::new(&source);
    parser.parse(0);
    parser.blocks
}

use alloc::vec::Vec;

use crate::model::*;

fn put_uvarint(out: &mut Vec<u8>, mut v: u32) {
    loop {
        let byte = (v & 0x7F) as u8;
        v >>= 7;
        if v == 0 {
            out.push(byte);
            break;
        }
        out.push(byte | 0x80);
    }
}

fn put_str(out: &mut Vec<u8>, s: &[u16]) {
    // UTF-16 code units, little endian, length in code units.
    put_uvarint(out, s.len() as u32);
    #[cfg(target_endian = "little")]
    {
        // SAFETY: a `&[u16]` is `len * 2` readable bytes; the little-endian byte order matches the
        // codec's low-byte-first format.
        let bytes = unsafe { core::slice::from_raw_parts(s.as_ptr() as *const u8, s.len() * 2) };
        out.extend_from_slice(bytes);
    }
    #[cfg(not(target_endian = "little"))]
    for &c in s {
        out.push((c & 0xFF) as u8);
        out.push((c >> 8) as u8);
    }
}

fn put_opt_str(out: &mut Vec<u8>, s: &Option<Vec<u16>>) {
    match s {
        None => out.push(0),
        Some(v) => {
            out.push(1);
            put_str(out, v);
        }
    }
}

fn put_int(out: &mut Vec<u8>, v: i32) {
    put_uvarint(out, v as u32);
}

fn put_opt_int(out: &mut Vec<u8>, v: Option<i32>) {
    match v {
        None => out.push(0),
        Some(x) => {
            out.push(1);
            put_int(out, x);
        }
    }
}

fn put_bool(out: &mut Vec<u8>, v: bool) {
    out.push(if v { 1 } else { 0 });
}

fn put_opt_bool(out: &mut Vec<u8>, v: Option<bool>) {
    match v {
        None => out.push(0),
        Some(true) => out.push(2),
        Some(false) => out.push(1),
    }
}

fn put_picture(out: &mut Vec<u8>, p: &Picture) {
    put_str(out, &p.alt);
    put_str(out, &p.target);
    out.push(p.kind);
    put_opt_str(out, &p.path);
    put_opt_str(out, &p.url);
}

fn put_inlines(out: &mut Vec<u8>, inl: &Inlines) {
    put_str(out, &inl.text);
    put_uvarint(out, inl.spans.len() as u32);
    for span in &inl.spans {
        put_int(out, span.start);
        put_int(out, span.end);
        match &span.kind {
            SpanKind::Bold => out.push(1),
            SpanKind::Italic => out.push(2),
            SpanKind::Strike => out.push(3),
            SpanKind::Code => out.push(4),
            SpanKind::Link(url) => {
                out.push(5);
                put_str(out, url);
            }
            SpanKind::PathCandidate { path, line } => {
                out.push(6);
                put_str(out, path);
                put_opt_int(out, *line);
            }
            SpanKind::Picture(p) => {
                out.push(7);
                put_picture(out, p);
            }
        }
    }
}

fn put_blocks(out: &mut Vec<u8>, blocks: &[Block]) {
    put_uvarint(out, blocks.len() as u32);
    for b in blocks {
        put_block(out, b);
    }
}

fn put_block(out: &mut Vec<u8>, b: &Block) {
    put_int(out, b.start);
    put_int(out, b.end);
    match &b.kind {
        BlockKind::Prose(inl) => {
            out.push(1);
            put_inlines(out, inl);
        }
        BlockKind::Heading { level, inlines } => {
            out.push(2);
            put_int(out, *level);
            put_inlines(out, inlines);
        }
        BlockKind::Quote(children) => {
            out.push(3);
            put_blocks(out, children);
        }
        BlockKind::ListItem {
            ordered,
            number,
            depth,
            first_in_list,
            inlines,
            children,
            checked,
        } => {
            out.push(4);
            put_bool(out, *ordered);
            put_opt_int(out, *number);
            put_int(out, *depth);
            put_bool(out, *first_in_list);
            put_inlines(out, inlines);
            put_blocks(out, children);
            put_opt_bool(out, *checked);
        }
        BlockKind::Code {
            info,
            text,
            copy_text,
            open,
            whole_part,
        } => {
            out.push(5);
            put_opt_str(out, info);
            put_str(out, text);
            put_str(out, copy_text);
            put_bool(out, *open);
            put_bool(out, *whole_part);
        }
        BlockKind::Table {
            header,
            aligns,
            rows,
        } => {
            out.push(6);
            put_uvarint(out, header.len() as u32);
            for h in header {
                put_inlines(out, h);
            }
            put_uvarint(out, aligns.len() as u32);
            for a in aligns {
                out.push(*a as u8);
            }
            put_uvarint(out, rows.len() as u32);
            for row in rows {
                put_uvarint(out, row.len() as u32);
                for cell in row {
                    put_inlines(out, cell);
                }
            }
        }
        BlockKind::PictureGroup(pictures) => {
            out.push(7);
            put_uvarint(out, pictures.len() as u32);
            for p in pictures {
                put_picture(out, p);
            }
        }
        BlockKind::AgentBlock { kind, items } => {
            out.push(8);
            out.push(*kind as u8);
            put_uvarint(out, items.len() as u32);
            for item in items {
                put_str(out, &item.text);
                put_opt_bool(out, item.done);
            }
        }
        BlockKind::Rule => out.push(9),
    }
}

pub fn encode_blocks_into(blocks: &[Block], out: &mut Vec<u8>) {
    put_blocks(out, blocks);
}

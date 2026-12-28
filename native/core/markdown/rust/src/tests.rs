use alloc::vec;
use alloc::vec::Vec;

use crate::block::parse_document;
use crate::model::{BlockKind, SpanKind};
use crate::parse_to_bytes;
use crate::text::u16s;

fn parse(text: &str, streaming: bool) -> Vec<crate::model::Block> {
    let source = u16s(text);
    parse_document(&u16s("p"), &source, streaming)
}

#[test]
fn parses_heading_prose_and_inline_spans() {
    let blocks = parse("# Title\n\nHello **bold** and `code`", false);
    assert_eq!(blocks.len(), 2);
    match &blocks[0].kind {
        BlockKind::Heading { level, inlines } => {
            assert_eq!(*level, 1);
            assert_eq!(inlines.text, u16s("Title"));
        }
        _ => panic!("expected heading"),
    }
    match &blocks[1].kind {
        BlockKind::Prose(inlines) => {
            assert_eq!(inlines.text, u16s("Hello bold and code"));
            assert_eq!(inlines.spans.len(), 2);
            assert!(matches!(inlines.spans[0].kind, SpanKind::Bold));
            assert_eq!((inlines.spans[0].start, inlines.spans[0].end), (6, 10));
            assert!(matches!(inlines.spans[1].kind, SpanKind::Code));
            assert_eq!((inlines.spans[1].start, inlines.spans[1].end), (15, 19));
        }
        _ => panic!("expected prose"),
    }
}

#[test]
fn parses_fence_tables_lists_and_quotes() {
    let blocks = parse(
        "```kotlin\nval x = 1\n```\n\n| a | b |\n| --- | --- |\n| 1 | 2 |\n\n- one\n- two\n\n> quote",
        false,
    );
    assert_eq!(blocks.len(), 5);
    match &blocks[0].kind {
        BlockKind::Code {
            info,
            text,
            copy_text,
            open,
            ..
        } => {
            assert_eq!(info.as_deref(), Some(&u16s("kotlin")[..]));
            assert_eq!(text, &u16s("val x = 1"));
            assert_eq!(copy_text, &u16s("val x = 1\n"));
            assert!(!open);
        }
        _ => panic!("expected code block"),
    }
    assert!(matches!(blocks[1].kind, BlockKind::Table { .. }));
    assert!(matches!(blocks[2].kind, BlockKind::ListItem { .. }));
    assert!(matches!(blocks[3].kind, BlockKind::ListItem { .. }));
    match &blocks[4].kind {
        BlockKind::Quote(children) => assert_eq!(children.len(), 1),
        _ => panic!("expected quote"),
    }
}

#[test]
fn streaming_draws_an_unfinished_last_line() {
    let streamed = parse("A paragraph with **unclosed", true);
    assert_eq!(streamed.len(), 1);
    match &streamed[0].kind {
        BlockKind::Prose(inlines) => {
            assert!(!inlines.text.is_empty());
            assert!(inlines.text.ends_with(&u16s("unclosed")));
        }
        _ => panic!("expected prose"),
    }
}

#[test]
fn streaming_keeps_an_open_fence_body() {
    let blocks = parse("```\nline one\nline two", true);
    assert_eq!(blocks.len(), 1);
    match &blocks[0].kind {
        BlockKind::Code { open, text, .. } => {
            assert!(*open);
            assert_eq!(text, &u16s("line one\nline two"));
        }
        _ => panic!("expected code block"),
    }
}

#[test]
fn comments_are_blanked_without_shifting_offsets() {
    let blocks = parse("before\n\n<!--\nhidden\n-->\n\nafter", false);
    assert_eq!(blocks.len(), 2);
    assert_eq!(blocks[0].start, 0);
    assert!(blocks[1].start > blocks[0].end);
    match (&blocks[0].kind, &blocks[1].kind) {
        (BlockKind::Prose(a), BlockKind::Prose(b)) => {
            assert_eq!(a.text, u16s("before"));
            assert_eq!(b.text, u16s("after"));
        }
        _ => panic!("expected two prose blocks"),
    }
}

#[test]
fn binary_codec_is_stable_and_nonempty() {
    let source = u16s("# H\n\n- item\n\n`code`");
    let bytes = parse_to_bytes(&u16s("p"), &source, false);
    assert!(!bytes.is_empty());
    // First byte is the unsigned varint block count (3: heading, list item, prose).
    assert_eq!(bytes[0], 3);
    let again = parse_to_bytes(&u16s("p"), &source, false);
    assert_eq!(bytes, again);
    let empty = parse_to_bytes(&u16s("p"), &u16s(""), false);
    assert_eq!(empty, vec![0]);
}

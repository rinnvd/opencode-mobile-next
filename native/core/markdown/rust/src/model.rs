use alloc::vec::Vec;

#[derive(Clone, PartialEq, Eq)]
pub struct Picture {
    pub alt: Vec<u16>,
    pub target: Vec<u16>,
    pub kind: u8, // 0 File, 1 Web, 2 Inert
    pub path: Option<Vec<u16>>,
    pub url: Option<Vec<u16>>,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Align {
    None = 0,
    Start = 1,
    Center = 2,
    End = 3,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum AgentBlockType {
    Choices = 0,
    Checklist = 1,
    Command = 2,
}

#[derive(Clone, PartialEq, Eq)]
pub struct AgentItem {
    pub text: Vec<u16>,
    pub done: Option<bool>,
}

#[derive(Clone, PartialEq, Eq)]
pub enum SpanKind {
    Bold,
    Italic,
    Strike,
    Code,
    Link(Vec<u16>),
    PathCandidate { path: Vec<u16>, line: Option<i32> },
    Picture(Picture),
}

#[derive(Clone, PartialEq, Eq)]
pub struct Span {
    pub start: i32,
    pub end: i32,
    pub kind: SpanKind,
}

#[derive(Clone, PartialEq, Eq)]
pub struct Inlines {
    pub text: Vec<u16>,
    pub spans: Vec<Span>,
}

impl Inlines {
    pub fn empty() -> Self {
        Inlines {
            text: Vec::new(),
            spans: Vec::new(),
        }
    }
}

#[derive(Clone, PartialEq, Eq)]
pub struct Block {
    pub start: i32,
    pub end: i32,
    pub kind: BlockKind,
}

#[derive(Clone, PartialEq, Eq)]
pub enum BlockKind {
    Prose(Inlines),
    Heading {
        level: i32,
        inlines: Inlines,
    },
    Quote(Vec<Block>),
    ListItem {
        ordered: bool,
        number: Option<i32>,
        depth: i32,
        first_in_list: bool,
        inlines: Inlines,
        children: Vec<Block>,
        checked: Option<bool>,
    },
    Code {
        info: Option<Vec<u16>>,
        text: Vec<u16>,
        copy_text: Vec<u16>,
        open: bool,
        whole_part: bool,
    },
    Table {
        header: Vec<Inlines>,
        aligns: Vec<Align>,
        rows: Vec<Vec<Inlines>>,
    },
    PictureGroup(Vec<Picture>),
    AgentBlock {
        kind: AgentBlockType,
        items: Vec<AgentItem>,
    },
    Rule,
}

impl Block {
    pub fn new(start: usize, end: usize, kind: BlockKind) -> Self {
        Block {
            start: start as i32,
            end: end as i32,
            kind,
        }
    }
}

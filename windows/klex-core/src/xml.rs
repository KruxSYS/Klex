//! Attribute helpers over `roxmltree` with the Android app's semantics (`PlexApi.kt`):
//! a blank attribute counts as missing, numbers that don't parse are missing, and a flag is
//! true for "1" or "true" (any case).

use roxmltree::{Document, Node, ParsingOptions};

/// Parses an XML reply. DTDs are refused (a reply or a stored `meta.xml` never has one).
pub fn parse(text: &str) -> Result<Document<'_>, roxmltree::Error> {
    Document::parse_with_options(
        text,
        ParsingOptions {
            allow_dtd: false,
            ..Default::default()
        },
    )
}

pub trait NodeExt<'a, 'i> {
    fn attr(&self, name: &str) -> Option<String>;
    fn attr_i32(&self, name: &str) -> Option<i32>;
    fn attr_i64(&self, name: &str) -> Option<i64>;
    fn attr_f64(&self, name: &str) -> Option<f64>;
    fn attr_bool(&self, name: &str) -> bool;
    /// A flag that may be absent: `None` when the attribute is missing or blank.
    fn attr_opt_bool(&self, name: &str) -> Option<bool>;
    /// Direct element children, optionally only those named `tag`.
    fn kids(&self, tag: Option<&str>) -> Vec<Node<'a, 'i>>;
    /// Element descendants (not the node itself) named `tag`, in document order.
    fn all(&self, tag: &str) -> Vec<Node<'a, 'i>>;
    fn tag(&self) -> &'a str;
}

fn trimmed_raw<'a>(n: &Node<'a, '_>, name: &str) -> Option<&'a str> {
    n.attribute(name).filter(|v| !v.trim().is_empty())
}

impl<'a, 'i> NodeExt<'a, 'i> for Node<'a, 'i> {
    fn attr(&self, name: &str) -> Option<String> {
        trimmed_raw(self, name).map(str::to_string)
    }
    fn attr_i32(&self, name: &str) -> Option<i32> {
        self.attribute(name)?.parse().ok()
    }
    fn attr_i64(&self, name: &str) -> Option<i64> {
        self.attribute(name)?.parse().ok()
    }
    fn attr_f64(&self, name: &str) -> Option<f64> {
        let v: f64 = self.attribute(name)?.trim().parse().ok()?;
        v.is_finite().then_some(v)
    }
    fn attr_bool(&self, name: &str) -> bool {
        self.attribute(name)
            .is_some_and(|v| v == "1" || v.eq_ignore_ascii_case("true"))
    }
    fn attr_opt_bool(&self, name: &str) -> Option<bool> {
        trimmed_raw(self, name).map(|v| v == "1" || v.eq_ignore_ascii_case("true"))
    }
    fn kids(&self, tag: Option<&str>) -> Vec<Node<'a, 'i>> {
        self.children()
            .filter(|c| c.is_element() && tag.is_none_or(|t| c.tag_name().name() == t))
            .collect()
    }
    fn all(&self, tag: &str) -> Vec<Node<'a, 'i>> {
        self.descendants()
            .skip(1)
            .filter(|c| c.is_element() && c.tag_name().name() == tag)
            .collect()
    }
    fn tag(&self) -> &'a str {
        self.tag_name().name()
    }
}

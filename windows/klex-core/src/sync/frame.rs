//! Outgoing frames written exactly as the Android app writes them.
//!
//! Android's `org.json` (libcore) keeps keys in insertion order, escapes `/` as `\/`, writes a
//! whole double as an integer (`rate: 1.0` → `1`) and has no spaces. Frames built here use the same
//! rules so the sync server (and the golden tests) see the same bytes from every Klex app.

use std::fmt::Write as _;

/// One JSON value of an outgoing frame.
#[derive(Debug, Clone, PartialEq)]
pub enum Val {
    Null,
    Bool(bool),
    Int(i64),
    Num(f64),
    Str(String),
    Obj(Obj),
    Arr(Vec<Val>),
}

/// A JSON object that keeps insertion order (a later `put` of the same key replaces in place).
#[derive(Debug, Clone, PartialEq, Default)]
pub struct Obj(pub Vec<(String, Val)>);

impl Obj {
    pub fn new() -> Self {
        Obj(Vec::new())
    }

    pub fn put(mut self, key: &str, v: impl Into<Val>) -> Self {
        let v = v.into();
        if let Some(slot) = self.0.iter_mut().find(|(k, _)| k == key) {
            slot.1 = v;
        } else {
            self.0.push((key.to_string(), v));
        }
        self
    }

    pub fn put_opt(self, key: &str, v: Option<impl Into<Val>>) -> Self {
        match v {
            Some(v) => self.put(key, v),
            None => self,
        }
    }

    pub fn get(&self, key: &str) -> Option<&Val> {
        self.0.iter().find(|(k, _)| k == key).map(|(_, v)| v)
    }

    pub fn has(&self, key: &str) -> bool {
        self.get(key).is_some()
    }

    pub fn str(&self, key: &str) -> Option<&str> {
        match self.get(key) {
            Some(Val::Str(s)) => Some(s),
            _ => None,
        }
    }
}

impl std::fmt::Display for Obj {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        let mut out = String::new();
        write_obj(&mut out, self);
        f.write_str(&out)
    }
}

impl From<bool> for Val {
    fn from(v: bool) -> Self {
        Val::Bool(v)
    }
}
impl From<i64> for Val {
    fn from(v: i64) -> Self {
        Val::Int(v)
    }
}
impl From<i32> for Val {
    fn from(v: i32) -> Self {
        Val::Int(v as i64)
    }
}
impl From<u64> for Val {
    fn from(v: u64) -> Self {
        Val::Int(v as i64)
    }
}
impl From<f64> for Val {
    fn from(v: f64) -> Self {
        Val::Num(v)
    }
}
impl From<&str> for Val {
    fn from(v: &str) -> Self {
        Val::Str(v.to_string())
    }
}
impl From<String> for Val {
    fn from(v: String) -> Self {
        Val::Str(v)
    }
}
impl From<&String> for Val {
    fn from(v: &String) -> Self {
        Val::Str(v.clone())
    }
}
impl From<Obj> for Val {
    fn from(v: Obj) -> Self {
        Val::Obj(v)
    }
}
impl<T: Into<Val>> From<Option<T>> for Val {
    fn from(v: Option<T>) -> Self {
        v.map(Into::into).unwrap_or(Val::Null)
    }
}

fn write_obj(out: &mut String, o: &Obj) {
    out.push('{');
    for (i, (k, v)) in o.0.iter().enumerate() {
        if i > 0 {
            out.push(',');
        }
        write_str(out, k);
        out.push(':');
        write_val(out, v);
    }
    out.push('}');
}

fn write_val(out: &mut String, v: &Val) {
    match v {
        Val::Null => out.push_str("null"),
        Val::Bool(b) => out.push_str(if *b { "true" } else { "false" }),
        Val::Int(n) => {
            let _ = write!(out, "{n}");
        }
        Val::Num(d) => {
            // libcore numberToString: a whole double prints as a long; -0.0 as "-0".
            if *d == 0.0 && d.is_sign_negative() {
                out.push_str("-0");
            } else if d.fract() == 0.0 && d.abs() < 9.2e18 {
                let _ = write!(out, "{}", *d as i64);
            } else {
                let _ = write!(out, "{d}");
            }
        }
        Val::Str(s) => write_str(out, s),
        Val::Obj(o) => write_obj(out, o),
        Val::Arr(a) => {
            out.push('[');
            for (i, v) in a.iter().enumerate() {
                if i > 0 {
                    out.push(',');
                }
                write_val(out, v);
            }
            out.push(']');
        }
    }
}

/// libcore JSONStringer.string: `"`, `\` and `/` get a backslash; \t \b \n \r \f by name;
/// other control characters as \u00XX; everything else as is.
fn write_str(out: &mut String, s: &str) {
    out.push('"');
    for c in s.chars() {
        match c {
            '"' | '\\' | '/' => {
                out.push('\\');
                out.push(c);
            }
            '\t' => out.push_str("\\t"),
            '\u{8}' => out.push_str("\\b"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\u{c}' => out.push_str("\\f"),
            c if (c as u32) <= 0x1f => {
                let _ = write!(out, "\\u{:04x}", c as u32);
            }
            c => out.push(c),
        }
    }
    out.push('"');
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn android_org_json_rules() {
        let o = Obj::new()
            .put("t", "x")
            .put("url", "http://a/b")
            .put("rate", 1.0)
            .put("half", 0.5)
            .put("n", Val::Null)
            .put("q", "a\"b\\c\n\u{1}");
        assert_eq!(
            o.to_string(),
            r#"{"t":"x","url":"http:\/\/a\/b","rate":1,"half":0.5,"n":null,"q":"a\"b\\c\n\u0001"}"#
        );
        // A second put of the same key keeps its place.
        assert_eq!(
            Obj::new().put("a", 1).put("b", 2).put("a", 3).to_string(),
            r#"{"a":3,"b":2}"#
        );
    }
}

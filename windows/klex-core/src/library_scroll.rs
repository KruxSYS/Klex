//! Library paging and A–Z decisions (ports of `PageWindow` and `LibraryScroll`). Pure.

use crate::letter_search::letter_of;
use crate::model::PlexItem;

/// Absolute-offset paging: a page with key K covers `[K, K+items)`; a prepend with key K covers
/// the items just before K.
pub mod page_window {
    #[derive(Debug, Clone, PartialEq, Eq)]
    pub struct PageResult {
        pub prev_key: Option<usize>,
        pub next_key: Option<usize>,
        pub items_before: usize,
        pub items_after: usize,
    }

    /// The (start, size) to fetch. ✅ A prepend loads the items *before* its key.
    pub fn request(prepend: bool, key: Option<i64>, load_size: usize) -> (usize, usize) {
        if prepend {
            let k = key.unwrap_or(0).max(0) as usize;
            let s = k.saturating_sub(load_size);
            (s, k - s)
        } else {
            (key.unwrap_or(0).max(0) as usize, load_size)
        }
    }

    /// Where to reload when a non-prepend page came back empty past the end of a shrunk list.
    pub fn retry_start(
        prepend: bool,
        start: usize,
        count: usize,
        total: usize,
        load_size: usize,
    ) -> Option<usize> {
        (!prepend && count == 0 && total > 0 && start >= total)
            .then(|| total.saturating_sub(load_size))
    }

    /// Keys and placeholder counts; advance by what the server actually returned.
    pub fn result(start: usize, count: usize, total: usize) -> PageResult {
        let end = start + count;
        PageResult {
            prev_key: (start > 0).then_some(start),
            next_key: (total > 0 && count > 0 && end < total).then_some(end),
            items_before: start.min(total),
            items_after: total.saturating_sub(end),
        }
    }
}

/// What the A–Z strip should mark.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum LetterPick {
    Clear,
    Keep,
    Show(char),
}

/// An item's strip letter: by its sort title, else its title.
pub fn item_letter(item: &PlexItem) -> char {
    let t = item
        .title_sort
        .as_deref()
        .filter(|t| !t.trim().is_empty())
        .unwrap_or(&item.title);
    letter_of(Some(t))
}

/// The current letter: a jump's anchor while it holds, else the first loaded grid item on screen
/// (`first..=last` are positions in the whole list, `rows_above` the header rows before the grid).
pub fn current_letter(
    first: i64,
    last: i64,
    rows_above: i64,
    grid_count: usize,
    peek: impl Fn(usize) -> Option<PlexItem>,
    anchor: Option<usize>,
) -> LetterPick {
    if grid_count == 0 {
        return LetterPick::Clear;
    }
    if let Some(a) = anchor.filter(|a| *a < grid_count) {
        return peek(a)
            .map(|i| LetterPick::Show(item_letter(&i)))
            .unwrap_or(LetterPick::Keep);
    }
    if first < 0 {
        return LetterPick::Keep;
    }
    let max = grid_count as i64 - 1;
    let from = (first - rows_above).clamp(0, max);
    let to = (last - rows_above).clamp(from, max);
    for i in from..=to {
        if let Some(item) = peek(i as usize) {
            return LetterPick::Show(item_letter(&item));
        }
    }
    LetterPick::Keep
}

/// A jump's target stays the anchor while it is on screen.
pub fn anchor_holds(first: i64, last: i64, rows_above: i64, anchor: Option<i64>) -> bool {
    match anchor {
        Some(a) if a >= 0 && first >= 0 => (first..=first.max(last)).contains(&(a + rows_above)),
        _ => false,
    }
}

/// BACK from a scrolled library goes to the top first (desktop: like touch, by scroll position).
pub fn back_goes_to_top(first_visible: i64) -> bool {
    first_visible > 0
}

#[cfg(test)]
mod tests {
    use super::page_window::*;
    use super::*;

    #[test]
    fn page_window_matches_android() {
        assert_eq!(request(false, None, 60), (0, 60));
        assert_eq!(request(false, Some(240), 60), (240, 60));
        assert_eq!(request(false, Some(-5), 60), (0, 60));
        assert_eq!(request(true, Some(240), 60), (180, 60));
        assert_eq!(request(true, Some(25), 60), (0, 25));
        assert_eq!(request(true, Some(0), 60), (0, 0));
        assert_eq!(
            result(120, 60, 1000),
            PageResult {
                prev_key: Some(120),
                next_key: Some(180),
                items_before: 120,
                items_after: 820
            }
        );
        assert_eq!(
            result(960, 40, 1000),
            PageResult {
                prev_key: Some(960),
                next_key: None,
                items_before: 960,
                items_after: 0
            }
        );
        assert_eq!(result(0, 60, 1000).prev_key, None);
        assert_eq!(result(120, 30, 1000).next_key, Some(150));
        assert_eq!(retry_start(false, 2000, 0, 1000, 60), Some(940));
        assert_eq!(retry_start(false, 50, 0, 20, 60), Some(0));
        assert_eq!(retry_start(false, 960, 40, 1000, 60), None);
        assert_eq!(retry_start(false, 0, 0, 0, 60), None);
        assert_eq!(retry_start(true, 2000, 0, 1000, 60), None);
        assert_eq!(result(2000, 0, 1000).items_before, 1000);
    }

    fn items() -> Vec<Option<PlexItem>> {
        let mk = |t: &str, sort: Option<&str>| {
            let mut i = PlexItem::new(t, t, "movie");
            i.title_sort = sort.map(str::to_string);
            Some(i)
        };
        vec![
            mk("2001", None),
            mk("The Abyss", Some("Abyss")),
            None,
            mk("Batman", Some(" ")),
            mk("Cars", None),
        ]
    }

    #[test]
    fn current_letter_uses_sort_title_and_skips_placeholders() {
        let v = items();
        let peek = |i: usize| v.get(i).cloned().flatten();
        assert_eq!(
            current_letter(0, 4, 0, 5, peek, None),
            LetterPick::Show('#')
        );
        assert_eq!(
            current_letter(1, 4, 0, 5, peek, None),
            LetterPick::Show('A')
        );
        // A placeholder borrows the next loaded item on screen; a blank sort title uses the title.
        assert_eq!(
            current_letter(2, 4, 0, 5, peek, None),
            LetterPick::Show('B')
        );
        assert_eq!(current_letter(2, 2, 0, 5, peek, None), LetterPick::Keep);
        // Header rows above the grid count first.
        assert_eq!(
            current_letter(0, 3, 2, 5, peek, None),
            LetterPick::Show('#')
        );
        assert_eq!(current_letter(0, 0, 0, 0, peek, None), LetterPick::Clear);
        assert_eq!(current_letter(-1, -1, 0, 5, peek, None), LetterPick::Keep);
        // The anchor wins while it holds.
        assert_eq!(
            current_letter(0, 4, 0, 5, peek, Some(4)),
            LetterPick::Show('C')
        );
        assert_eq!(current_letter(0, 4, 0, 5, peek, Some(2)), LetterPick::Keep);
    }

    #[test]
    fn anchor_and_back() {
        assert!(anchor_holds(10, 20, 2, Some(15)));
        assert!(!anchor_holds(10, 20, 2, Some(19)));
        assert!(!anchor_holds(10, 20, 0, None));
        assert!(!anchor_holds(-1, 20, 0, Some(5)));
        assert!(back_goes_to_top(3));
        assert!(!back_goes_to_top(0));
    }
}

//! Where a letter starts in a title-sorted list read a page at a time (port of `LetterSearch`).

use std::future::Future;

/// A title's A–Z strip letter; anything else is '#'.
pub fn letter_of(s: Option<&str>) -> char {
    let Some(c) = s.map(str::trim).and_then(|t| t.chars().next()) else {
        return '#';
    };
    let up = c.to_uppercase().next().unwrap_or(c);
    if up.is_ascii_uppercase() { up } else { '#' }
}

/// The offset of the first title whose letter is at or after `target` (the end when none), by a
/// binary search over pages for the first page that reaches the letter.
/// ✅ Not the first page whose letters *span* the target: a letter that began on the page before
/// the one probed was entered mid-way.
pub async fn find_start<F, Fut, E>(
    total: usize,
    page_size: usize,
    target: char,
    mut fetch: F,
) -> Result<usize, E>
where
    F: FnMut(usize, usize) -> Fut,
    Fut: Future<Output = Result<Vec<String>, E>>,
{
    if total == 0 || page_size == 0 {
        return Ok(0);
    }
    let (mut lo, mut hi) = (0i64, ((total - 1) / page_size) as i64);
    let mut found: Option<(usize, Vec<String>)> = None;
    while lo <= hi {
        let mid = ((lo + hi) / 2) as usize;
        let titles = fetch(mid * page_size, page_size).await?;
        match titles.last() {
            Some(last) if letter_of(Some(last)) >= target => {
                found = Some((mid, titles));
                hi = mid as i64 - 1;
            }
            Some(_) => lo = mid as i64 + 1,
            None => hi = mid as i64 - 1, // past the real end (the library shrank)
        }
    }
    let Some((page, titles)) = found else {
        return Ok(total - 1);
    };
    let idx = titles
        .iter()
        .position(|t| letter_of(Some(t)) >= target)
        .unwrap_or(0);
    Ok((page * page_size + idx).min(total - 1))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::cell::Cell;
    use std::convert::Infallible;

    fn library(counts: &[(char, usize)]) -> Vec<String> {
        counts
            .iter()
            .flat_map(|&(c, n)| {
                (0..n).map(move |i| {
                    if c == '#' {
                        format!("1{i}")
                    } else {
                        format!("{c} title {i}")
                    }
                })
            })
            .collect()
    }

    fn find(titles: &[String], target: char, page: usize, fetches: &Cell<usize>) -> usize {
        fetches.set(0);
        let fut = find_start::<_, _, Infallible>(titles.len(), page, target, |s, n| {
            fetches.set(fetches.get() + 1);
            std::future::ready(Ok(titles.iter().skip(s).take(n).cloned().collect()))
        });
        block_on(fut).unwrap()
    }

    fn block_on<F: Future>(f: F) -> F::Output {
        tokio::runtime::Builder::new_current_thread()
            .build()
            .unwrap()
            .block_on(f)
    }

    fn expected(titles: &[String], target: char) -> usize {
        titles
            .iter()
            .position(|t| letter_of(Some(t)) >= target)
            .unwrap_or(titles.len() - 1)
    }

    #[test]
    fn letter_spanning_pages_starts_at_its_first_title() {
        let t = library(&[
            ('#', 3),
            ('A', 40),
            ('B', 57),
            ('C', 51),
            ('D', 30),
            ('Z', 9),
        ]);
        assert_eq!(find(&t, 'C', 10, &Cell::new(0)), 100);
    }

    #[test]
    fn matches_linear_search_for_every_letter_and_page_size() {
        let t = library(&[
            ('#', 5),
            ('A', 33),
            ('C', 1),
            ('D', 120),
            ('M', 17),
            ('S', 64),
            ('T', 2),
        ]);
        for page in [1, 7, 10, 120, 500] {
            for target in std::iter::once('#').chain('A'..='Z') {
                assert_eq!(
                    find(&t, target, page, &Cell::new(0)),
                    expected(&t, target),
                    "letter {target} page {page}"
                );
            }
        }
    }

    #[test]
    fn missing_letter_lands_on_the_next_one() {
        let t = library(&[('A', 20), ('D', 20)]);
        assert_eq!(find(&t, 'B', 10, &Cell::new(0)), 20);
        assert_eq!(find(&t, 'Z', 10, &Cell::new(0)), 39);
    }

    #[test]
    fn fetches_are_logarithmic() {
        let t = library(&[('A', 3000), ('B', 3000)]);
        let n = Cell::new(0);
        find(&t, 'B', 120, &n);
        assert!(n.get() <= 7, "fetches={}", n.get());
    }

    #[test]
    fn empty_or_shrunk_library() {
        let empty =
            find_start::<_, _, Infallible>(0, 120, 'A', |_, _| std::future::ready(Ok(vec![])));
        assert_eq!(block_on(empty).unwrap(), 0);
        let t = library(&[('A', 10), ('B', 10)]);
        let shrunk = find_start::<_, _, Infallible>(50, 10, 'B', |s, n| {
            std::future::ready(Ok(t.iter().skip(s).take(n).cloned().collect()))
        });
        assert_eq!(block_on(shrunk).unwrap(), 10);
    }

    #[test]
    fn letter_of_normalises() {
        assert_eq!(letter_of(None), '#');
        assert_eq!(letter_of(Some("  ")), '#');
        assert_eq!(letter_of(Some("2001")), '#');
        assert_eq!(letter_of(Some(" alien")), 'A');
        assert_eq!(letter_of(Some("Élan")), '#');
    }
}

//! Back history shared by the top bar's ←, the mouse back button, Alt+← and Backspace. Entries
//! keep the screens themselves (loaded data, scroll offsets, selections), so going back restores
//! them as they were.

/// The most screens kept for Back.
pub const MAX_HISTORY: usize = 30;

pub struct History<E> {
    entries: Vec<E>,
}

impl<E> Default for History<E> {
    fn default() -> Self {
        History {
            entries: Vec::new(),
        }
    }
}

impl<E> History<E> {
    /// Remembers the screen being left; the oldest falls off past [`MAX_HISTORY`].
    pub fn push(&mut self, e: E) {
        self.entries.push(e);
        if self.entries.len() > MAX_HISTORY {
            self.entries.remove(0);
        }
    }
    /// The screen to go back to.
    pub fn back(&mut self) -> Option<E> {
        self.entries.pop()
    }
    pub fn can_go_back(&self) -> bool {
        !self.entries.is_empty()
    }
    pub fn len(&self) -> usize {
        self.entries.len()
    }
    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }
    pub fn clear(&mut self) {
        self.entries.clear();
    }
    /// Drops entries the predicate rejects (e.g. a library whose source was removed).
    pub fn retain(&mut self, f: impl FnMut(&E) -> bool) {
        self.entries.retain(f);
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum BackKind {
    /// The top bar's ←, the mouse back button, Alt+←: straight to the previous screen.
    Navigate,
    /// Esc / Backspace (outside a text field): the screen may use it first (Android BACK order:
    /// Details steps from episodes to Play, a scrolled library returns to its top).
    Key,
}

/// Which key / button asked for Back this frame.
pub fn back_request(ctx: &egui::Context) -> Option<BackKind> {
    let typing = ctx.text_edit_focused();
    ctx.input(|i| {
        if i.pointer.button_pressed(egui::PointerButton::Extra1)
            || (i.modifiers.alt && i.key_pressed(egui::Key::ArrowLeft))
        {
            Some(BackKind::Navigate)
        } else if (!typing && i.key_pressed(egui::Key::Backspace))
            || i.key_pressed(egui::Key::Escape)
        {
            Some(BackKind::Key)
        } else {
            None
        }
    })
}

/// Ctrl+K anywhere, or `/` outside a text field: open Search.
pub fn search_requested(ctx: &egui::Context) -> bool {
    let typing = ctx.text_edit_focused();
    ctx.input(|i| {
        // ✅ With Ctrl held, X11 reports the logical key as a control character: match the
        // physical K too (found on the Linux rig: Ctrl+K did nothing).
        let ctrl_k = i.events.iter().any(|e| {
            matches!(e, egui::Event::Key { key, physical_key, pressed: true, modifiers, .. }
                if modifiers.command
                    && (*key == egui::Key::K || *physical_key == Some(egui::Key::K)))
        });
        ctrl_k || (!typing && i.key_pressed(egui::Key::Slash) && !i.modifiers.shift)
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn back_returns_in_reverse_order() {
        let mut h = History::default();
        h.push("home");
        h.push("movies");
        assert!(h.can_go_back());
        assert_eq!(h.back(), Some("movies"));
        assert_eq!(h.back(), Some("home"));
        assert_eq!(h.back(), None);
        assert!(!h.can_go_back());
    }

    #[test]
    fn oldest_entries_fall_off() {
        let mut h = History::default();
        for i in 0..(MAX_HISTORY + 5) {
            h.push(i);
        }
        assert_eq!(h.len(), MAX_HISTORY);
        let mut last = None;
        while let Some(e) = h.back() {
            last = Some(e);
        }
        assert_eq!(last, Some(5));
    }

    #[test]
    fn retain_drops_entries() {
        let mut h = History::default();
        h.push(1);
        h.push(2);
        h.push(3);
        h.retain(|e| *e != 2);
        assert_eq!(h.back(), Some(3));
        assert_eq!(h.back(), Some(1));
    }
}

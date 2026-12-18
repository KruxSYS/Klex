//! Screen changes: the new screen fades in and slides 12 pt (from the right going forward, from
//! the left going back) over `theme::BASE`, ease-out. Reduce motion keeps a short plain fade.

use std::time::Instant;

use egui::{Rect, Ui, vec2};

use crate::theme;
use crate::ui::motion;

#[derive(Clone, Copy)]
pub struct Transition {
    at: Instant,
    /// +1 forward (new screen comes from the right), -1 back.
    dir: f32,
}

impl Default for Transition {
    fn default() -> Self {
        Transition {
            at: Instant::now(),
            dir: 1.0,
        }
    }
}

impl Transition {
    pub fn forward() -> Transition {
        Transition {
            at: Instant::now(),
            dir: 1.0,
        }
    }
    pub fn back() -> Transition {
        Transition {
            at: Instant::now(),
            dir: -1.0,
        }
    }

    /// The rect to lay the screen out in this frame, and sets the fade on `ui`.
    pub fn apply(&self, ui: &mut Ui, rect: Rect) -> Rect {
        let secs = if motion::reduced() { 0.12 } else { theme::BASE };
        let t = motion::progress(ui.ctx(), self.at, secs);
        if t < 1.0 {
            ui.multiply_opacity(t);
        }
        if motion::reduced() || t >= 1.0 {
            rect
        } else {
            rect.translate(vec2((1.0 - t) * 12.0 * self.dir, 0.0))
        }
    }
}

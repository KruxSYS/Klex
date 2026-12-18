//! Interaction states shared by every component: hover / pressed / keyboard focus / disabled.
//! The white focus ring shows only when focus came from the keyboard (Tab, arrows), never after
//! a click, as on the web.

use egui::{Context, Id, Rect, Response, Stroke, StrokeKind, Ui};

use crate::theme;

const KBD: &str = "klex-keyboard-nav";
const FORCE: &str = "klex-force-state";

/// Call once per frame: notes whether the last input was the keyboard or the pointer.
pub fn track(ctx: &Context) {
    let (keys, pointer) = ctx.input(|i| {
        (
            i.events.iter().any(|e| {
                matches!(
                    e,
                    egui::Event::Key {
                        key: egui::Key::Tab
                            | egui::Key::ArrowDown
                            | egui::Key::ArrowUp
                            | egui::Key::ArrowLeft
                            | egui::Key::ArrowRight,
                        pressed: true,
                        ..
                    }
                )
            }),
            i.pointer.any_pressed() || i.pointer.delta() != egui::Vec2::ZERO,
        )
    });
    if keys || pointer {
        ctx.data_mut(|d| d.insert_temp(Id::unique(KBD), keys));
    }
}

pub fn keyboard(ctx: &Context) -> bool {
    ctx.data(|d| d.get_temp::<bool>(Id::unique(KBD)).unwrap_or(false))
}

/// What a component should look like this frame.
#[derive(Clone, Copy, Debug, PartialEq, Eq, Default)]
pub struct State {
    pub hovered: bool,
    pub pressed: bool,
    pub focused: bool,
    pub disabled: bool,
}

impl State {
    pub fn of(ui: &Ui, r: &Response) -> State {
        if let Some(f) = ui.data(|d| d.get_temp::<State>(Id::unique(FORCE))) {
            return f;
        }
        State {
            hovered: r.hovered(),
            pressed: r.is_pointer_button_down_on(),
            focused: r.has_focus() && keyboard(ui.ctx()),
            disabled: !ui.is_enabled(),
        }
    }
    /// Hover or keyboard focus: the "lit" look.
    pub fn lit(&self) -> bool {
        (self.hovered || self.focused) && !self.disabled
    }
}

/// TEST ONLY (the component gallery): draws everything inside `add` in a fixed state.
pub fn forced<R>(ui: &mut Ui, st: State, add: impl FnOnce(&mut Ui) -> R) -> R {
    ui.data_mut(|d| d.insert_temp(Id::unique(FORCE), st));
    let r = add(ui);
    ui.data_mut(|d| d.remove::<State>(Id::unique(FORCE)));
    r
}

/// The white focus ring around `rect`.
pub fn ring(ui: &Ui, st: State, rect: Rect) {
    if st.focused {
        ui.painter().rect_stroke(
            rect.expand(1.0),
            theme::RADIUS,
            Stroke::new(2.0, theme::FOCUS),
            StrokeKind::Outside,
        );
    }
}

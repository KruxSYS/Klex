//! The KruxSYS component set (theme.rs has the tokens). Every screen builds from these: buttons,
//! inputs, cards, rows, section headers, states, toasts, dialogs, motion.

pub mod buttons;
pub mod cards;
pub mod feedback;
pub mod focus;
pub mod fonts;
#[cfg(debug_assertions)]
pub mod gallery;
pub mod hrow;
pub mod icons;
pub mod inputs;
pub mod layout;
pub mod motion;
pub mod text;

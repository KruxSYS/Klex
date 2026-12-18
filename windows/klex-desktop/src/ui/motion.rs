//! Motion: one place for durations, easing and Reduce motion, so nothing repaints once animations
//! settle. egui's `animate_*` helpers request repaints only while a value is in flight; the
//! clock-based effects here (`progress`) ask for one more frame only while they are running.

use std::sync::atomic::{AtomicBool, Ordering};
use std::time::Instant;

use egui::{Context, Id};

use crate::theme;

static REDUCE: AtomicBool = AtomicBool::new(false);

/// Settings › Appearance › Reduce motion: slides and scales become instant, fades get shorter.
pub fn set_reduce(on: bool) {
    REDUCE.store(on, Ordering::Relaxed);
}
pub fn reduced() -> bool {
    REDUCE.load(Ordering::Relaxed)
}

/// A colour/opacity change (kept under Reduce motion, shortened).
pub fn fade(ctx: &Context, id: Id, on: bool, secs: f32) -> f32 {
    let t = if reduced() { secs.min(0.12) } else { secs };
    ctx.animate_bool_with_time_and_easing(id, on, t, theme::ease_out)
}

/// A movement or scale (instant under Reduce motion).
pub fn movement(ctx: &Context, id: Id, on: bool, secs: f32) -> f32 {
    let t = if reduced() { 0.0 } else { secs };
    ctx.animate_bool_with_time_and_easing(id, on, t, theme::ease_out)
}

/// How much a hover lift scales (`amount`, e.g. 0.04 = 4 %): none under Reduce motion, where a
/// lit card keeps its size and only its ring and colours change.
pub fn scale(amount: f32) -> f32 {
    if reduced() { 0.0 } else { amount }
}

/// A value easing toward `target` (instant under Reduce motion).
pub fn value(ctx: &Context, id: Id, target: f32, secs: f32) -> f32 {
    let t = if reduced() { 0.0 } else { secs };
    ctx.animate_value_with_time(id, target, t)
}

/// Jumps an animated value to `v` with no animation (e.g. after the user scrolled by hand).
pub fn snap(ctx: &Context, id: Id, v: f32) {
    ctx.animate_value_with_time(id, v, 0.0);
}

/// Eased progress 0‥1 of a clock-based effect that started at `since` and lasts `secs`; asks for
/// another frame only while it runs.
pub fn progress(ctx: &Context, since: Instant, secs: f32) -> f32 {
    let p = (since.elapsed().as_secs_f32() / secs.max(0.001)).clamp(0.0, 1.0);
    if p < 1.0 {
        ctx.request_repaint();
    }
    theme::ease_out(p)
}

/// TEST ONLY (debug builds, `KLEX_FRAME_STATS=<file>`): appends one line per painted frame
/// (milliseconds since start), the evidence that an idle screen doesn't repaint.
#[cfg(debug_assertions)]
pub struct FrameStats {
    out: std::io::BufWriter<std::fs::File>,
    start: Instant,
}

#[cfg(debug_assertions)]
impl FrameStats {
    pub fn from_env() -> Option<FrameStats> {
        let path = std::env::var_os("KLEX_FRAME_STATS")?;
        let file = std::fs::File::create(path).ok()?;
        Some(FrameStats {
            out: std::io::BufWriter::new(file),
            start: Instant::now(),
        })
    }
    pub fn tick(&mut self, ctx: &Context) {
        use std::io::Write;
        // Why this frame was painted (egui's record of the previous frame's repaint requests).
        let why: Vec<String> = ctx
            .repaint_causes()
            .iter()
            .map(|c| {
                format!(
                    "{}:{} {}",
                    c.file.rsplit('/').next().unwrap_or(c.file),
                    c.line,
                    c.reason
                )
            })
            .collect();
        let _ = writeln!(
            self.out,
            "{} {}",
            self.start.elapsed().as_millis(),
            why.join(" | ")
        );
        let _ = self.out.flush();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reduce_motion_makes_movement_instant() {
        let ctx = Context::default();
        let mut v = 0.0;
        let mut frame = |on: bool| {
            let mut out = ctx.run_ui(Default::default(), |ui| {
                v = movement(ui.ctx(), Id::unique("m"), on, 0.2);
            });
            out.textures_delta.clear();
            v
        };
        frame(false);
        set_reduce(true);
        let moved = frame(true);
        set_reduce(false);
        assert_eq!(moved, 1.0);
    }
}

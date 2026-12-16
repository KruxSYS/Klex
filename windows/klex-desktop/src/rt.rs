//! The background runtime: async work runs on tokio threads; the UI polls for results each
//! frame and is woken (`request_repaint`) when one arrives.

use std::future::Future;
use std::sync::OnceLock;

use tokio::sync::oneshot;

static RT: OnceLock<tokio::runtime::Runtime> = OnceLock::new();

pub fn rt() -> &'static tokio::runtime::Runtime {
    RT.get_or_init(|| {
        tokio::runtime::Builder::new_multi_thread()
            .worker_threads(4)
            .thread_name("klex-io")
            .enable_all()
            .build()
            .expect("tokio runtime")
    })
}

/// A result still on its way.
pub type Pending<T> = Option<oneshot::Receiver<T>>;

/// Runs `f` in the background; the UI is repainted when it finishes.
pub fn task<T, F>(ctx: &egui::Context, f: F) -> Pending<T>
where
    T: Send + 'static,
    F: Future<Output = T> + Send + 'static,
{
    let (tx, rx) = oneshot::channel();
    let ctx = ctx.clone();
    rt().spawn(async move {
        let v = f.await;
        let _ = tx.send(v);
        ctx.request_repaint();
    });
    Some(rx)
}

/// Fire and forget (reports that must outlive a screen).
pub fn fire<F>(f: F)
where
    F: Future<Output = ()> + Send + 'static,
{
    rt().spawn(f);
}

/// The result, once (then the slot is empty).
pub fn ready<T>(p: &mut Pending<T>) -> Option<T> {
    let rx = p.as_mut()?;
    match rx.try_recv() {
        Ok(v) => {
            *p = None;
            Some(v)
        }
        Err(oneshot::error::TryRecvError::Empty) => None,
        Err(oneshot::error::TryRecvError::Closed) => {
            *p = None;
            None
        }
    }
}

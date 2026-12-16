//! The sync server connection (port of Android `SyncSocket`): one WebSocket at a time, the opening
//! `auth` frame before anything queued, a send queue until the socket is open, reconnect with
//! 1 s → 30 s backoff while the caller wants it, and the ping/pong clock.
//!
//! The connection runs as one task on the tokio runtime; the caller talks to it through
//! [`SyncSocket`] and reads [`SyncEvent`]s in arrival order. Events from a socket that has since
//! been closed or replaced never reach the caller: each connection is one loop iteration.

use std::sync::atomic::{AtomicBool, AtomicU32, Ordering};
use std::sync::{Arc, Mutex};
use std::time::Duration;

use futures_util::{SinkExt, StreamExt};
use serde_json::Value;
use tokio::sync::mpsc;
use tokio_tungstenite::tungstenite::Message;
use tokio_tungstenite::tungstenite::protocol::CloseFrame;
use tokio_tungstenite::tungstenite::protocol::frame::coding::CloseCode;

use super::errors::{Failure, describe_close, describe_failure};
use super::frame::Obj;
use super::logic::{CLOCK_PING_MS, ServerClock, reconnect_delay_ms};
use super::protocol::{is_terminal_close_code, ping};

/// What the connection tells its owner, in arrival order.
#[derive(Debug, Clone)]
pub enum SyncEvent {
    /// The socket opened; the opening frame and anything queued have been sent.
    Open,
    /// A server message (pongs are consumed for the clock).
    Message(Value),
    /// The socket was lost; `retrying` says whether a reconnect is scheduled.
    Lost {
        reason: String,
        retrying: bool,
        terminal: bool,
    },
    /// The retry delay elapsed: re-send hello (sending opens a new socket).
    ReconnectDue,
}

/// The first frame of every connection, read at each open (a Home-user switch is picked up).
pub type Opening = Arc<dyn Fn() -> Option<Obj> + Send + Sync>;
/// Called after each event is queued (e.g. egui's `request_repaint`).
pub type Wake = Arc<dyn Fn() + Send + Sync>;

enum Cmd {
    Send(String),
    Close,
}

/// A handle on the connection task. Dropping it closes the connection.
pub struct SyncSocket {
    cmd: mpsc::UnboundedSender<Cmd>,
    pub clock: Arc<Mutex<ServerClock>>,
    open: Arc<AtomicBool>,
    /// Whether a lost socket should be retried (in a room). Set by the owner.
    retry: Arc<AtomicBool>,
    attempts: Arc<AtomicU32>,
    reconnecting: Arc<AtomicBool>,
}

impl SyncSocket {
    /// Starts the connection task on `rt` (it connects on the first send).
    pub fn start(
        rt: &tokio::runtime::Handle,
        url: String,
        opening: Opening,
        wake: Wake,
    ) -> (SyncSocket, mpsc::UnboundedReceiver<SyncEvent>) {
        let (cmd_tx, cmd_rx) = mpsc::unbounded_channel();
        let (ev_tx, ev_rx) = mpsc::unbounded_channel();
        let s = SyncSocket {
            cmd: cmd_tx,
            clock: Arc::new(Mutex::new(ServerClock::default())),
            open: Arc::new(AtomicBool::new(false)),
            retry: Arc::new(AtomicBool::new(false)),
            attempts: Arc::new(AtomicU32::new(0)),
            reconnecting: Arc::new(AtomicBool::new(false)),
        };
        let task = Task {
            url,
            opening,
            wake,
            events: ev_tx,
            clock: s.clock.clone(),
            open: s.open.clone(),
            retry: s.retry.clone(),
            attempts: s.attempts.clone(),
            reconnecting: s.reconnecting.clone(),
        };
        rt.spawn(task.run(cmd_rx));
        (s, ev_rx)
    }

    /// Send now if open; otherwise queue it and connect. Dropped while waiting to reconnect.
    pub fn send(&self, frame: &Obj) {
        let _ = self.cmd.send(Cmd::Send(frame.to_string()));
    }

    /// Close on purpose: no reconnect, nothing left queued. The task ends.
    pub fn close(&self) {
        self.retry.store(false, Ordering::SeqCst);
        let _ = self.cmd.send(Cmd::Close);
    }

    pub fn is_open(&self) -> bool {
        self.open.load(Ordering::SeqCst)
    }

    pub fn is_reconnecting(&self) -> bool {
        self.reconnecting.load(Ordering::SeqCst)
    }

    pub fn set_retry(&self, on: bool) {
        self.retry.store(on, Ordering::SeqCst);
    }

    /// Whether the join being confirmed came from a reconnect; resets the backoff either way.
    pub fn consume_reconnect(&self) -> bool {
        self.attempts.swap(0, Ordering::SeqCst) > 0
    }

    pub fn project_host_pos(&self, now_ms: i64, pos_ms: i64, playing: bool) -> i64 {
        self.clock
            .lock()
            .unwrap()
            .project_host_pos(now_ms, pos_ms, playing)
    }
}

impl Drop for SyncSocket {
    fn drop(&mut self) {
        let _ = self.cmd.send(Cmd::Close);
    }
}

pub fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

struct Task {
    url: String,
    opening: Opening,
    wake: Wake,
    events: mpsc::UnboundedSender<SyncEvent>,
    clock: Arc<Mutex<ServerClock>>,
    open: Arc<AtomicBool>,
    retry: Arc<AtomicBool>,
    attempts: Arc<AtomicU32>,
    reconnecting: Arc<AtomicBool>,
}

type Ws =
    tokio_tungstenite::WebSocketStream<tokio_tungstenite::MaybeTlsStream<tokio::net::TcpStream>>;

impl Task {
    fn emit(&self, e: SyncEvent) {
        let _ = self.events.send(e);
        (self.wake)();
    }

    async fn run(self, mut cmds: mpsc::UnboundedReceiver<Cmd>) {
        let mut pending: std::collections::VecDeque<String> = Default::default();
        loop {
            // Idle: wait for a send (which connects) or a close.
            if pending.is_empty() {
                match cmds.recv().await {
                    None | Some(Cmd::Close) => return,
                    Some(Cmd::Send(p)) => pending.push_back(p),
                }
            }
            if self.url.trim().is_empty() {
                pending.clear();
                continue;
            }
            let ws = match connect(&self.url).await {
                Ok(ws) => ws,
                Err(f) => {
                    pending.clear();
                    let reason = describe_failure(&f, &self.url);
                    if !self.lost(reason, false, &mut cmds).await {
                        return;
                    }
                    continue;
                }
            };
            match self.serve(ws, &mut pending, &mut cmds).await {
                Served::Closed => return,
                Served::Lost { reason, terminal } => {
                    pending.clear(); // stale by the time we're back, and must not precede the hello
                    if !self.lost(reason, terminal, &mut cmds).await {
                        return;
                    }
                }
            }
        }
    }

    /// Reports a loss and waits out the backoff when retrying. False = closed meanwhile.
    async fn lost(
        &self,
        reason: String,
        terminal: bool,
        cmds: &mut mpsc::UnboundedReceiver<Cmd>,
    ) -> bool {
        self.open.store(false, Ordering::SeqCst);
        let retrying = !terminal && self.retry.load(Ordering::SeqCst);
        self.emit(SyncEvent::Lost {
            reason,
            retrying,
            terminal,
        });
        if !retrying {
            return true;
        }
        let n = self.attempts.fetch_add(1, Ordering::SeqCst);
        let delay = Duration::from_millis(reconnect_delay_ms(n));
        self.reconnecting.store(true, Ordering::SeqCst);
        let sleep = tokio::time::sleep(delay);
        tokio::pin!(sleep);
        // Between the loss and the retry nothing may open a socket or be queued.
        loop {
            tokio::select! {
                _ = &mut sleep => break,
                c = cmds.recv() => match c {
                    None | Some(Cmd::Close) => { self.reconnecting.store(false, Ordering::SeqCst); return false; }
                    Some(Cmd::Send(_)) => {}
                },
            }
        }
        self.reconnecting.store(false, Ordering::SeqCst);
        self.emit(SyncEvent::ReconnectDue);
        true
    }

    async fn serve(
        &self,
        ws: Ws,
        pending: &mut std::collections::VecDeque<String>,
        cmds: &mut mpsc::UnboundedReceiver<Cmd>,
    ) -> Served {
        let (mut tx, mut rx) = ws.split();
        // auth goes first: the server answers listHosts/hello only for a verified connection.
        if let Some(first) = (self.opening)()
            && tx.send(Message::text(first.to_string())).await.is_err()
        {
            return Served::Lost {
                reason: "send failed".into(),
                terminal: false,
            };
        }
        while let Some(p) = pending.pop_front() {
            if tx.send(Message::text(p)).await.is_err() {
                return Served::Lost {
                    reason: "send failed".into(),
                    terminal: false,
                };
            }
        }
        self.clock.lock().unwrap().reset();
        self.open.store(true, Ordering::SeqCst);
        self.emit(SyncEvent::Open);

        // A few quick samples first so the first sync is already compensated.
        let mut quick = 3u32;
        let mut next_ping = tokio::time::Instant::now();
        loop {
            tokio::select! {
                _ = tokio::time::sleep_until(next_ping) => {
                    let _ = tx.send(Message::text(ping(now_ms()).to_string())).await;
                    next_ping = tokio::time::Instant::now() + if quick > 1 {
                        quick -= 1;
                        Duration::from_millis(400)
                    } else {
                        Duration::from_millis(CLOCK_PING_MS)
                    };
                }
                c = cmds.recv() => match c {
                    None | Some(Cmd::Close) => {
                        self.open.store(false, Ordering::SeqCst);
                        let _ = tx.send(Message::Close(Some(CloseFrame { code: CloseCode::Normal, reason: "disconnect".into() }))).await;
                        let _ = tx.close().await;
                        return Served::Closed;
                    }
                    Some(Cmd::Send(p)) => {
                        if tx.send(Message::text(p)).await.is_err() {
                            return Served::Lost { reason: "send failed".into(), terminal: false };
                        }
                    }
                },
                m = rx.next() => match m {
                    Some(Ok(Message::Text(t))) => self.on_text(t.as_str()),
                    Some(Ok(Message::Close(frame))) => {
                        let (code, reason) = frame.map(|f| (u16::from(f.code), f.reason.to_string())).unwrap_or((1005, String::new()));
                        return Served::Lost { reason: describe_close(code, Some(&reason)), terminal: is_terminal_close_code(code) };
                    }
                    Some(Ok(_)) => {}
                    Some(Err(e)) => return Served::Lost { reason: e.to_string(), terminal: false },
                    None => return Served::Lost { reason: describe_close(1006, None), terminal: false },
                },
            }
        }
    }

    fn on_text(&self, text: &str) {
        let Ok(msg) = serde_json::from_str::<Value>(text) else {
            eprintln!("klex: bad sync message ({} bytes)", text.len());
            return;
        };
        if msg.get("t").and_then(Value::as_str) == Some("pong") {
            if let (Some(ts), Some(st)) = (
                msg.get("ts").and_then(Value::as_f64),
                msg.get("serverTime").and_then(Value::as_f64),
            ) {
                self.clock
                    .lock()
                    .unwrap()
                    .add_sample(now_ms(), ts as i64, st as i64);
            }
            return;
        }
        self.emit(SyncEvent::Message(msg));
    }
}

enum Served {
    Closed,
    Lost { reason: String, terminal: bool },
}

async fn connect(url: &str) -> Result<Ws, Failure> {
    crate::http::install_crypto();
    let connector = if url.starts_with("wss:") {
        use rustls_platform_verifier::ConfigVerifierExt;
        let cfg = rustls::ClientConfig::with_platform_verifier()
            .map_err(|e| Failure::Tls(e.to_string()))?;
        Some(tokio_tungstenite::Connector::Rustls(Arc::new(cfg)))
    } else {
        None
    };
    let fut = tokio_tungstenite::connect_async_tls_with_config(url, None, true, connector);
    match tokio::time::timeout(Duration::from_secs(15), fut).await {
        Err(_) => Err(Failure::Timeout),
        Ok(Ok((ws, _))) => Ok(ws),
        Ok(Err(e)) => Err(classify(e)),
    }
}

fn classify(e: tokio_tungstenite::tungstenite::Error) -> Failure {
    use tokio_tungstenite::tungstenite::Error as E;
    match e {
        E::Http(resp) => Failure::Http(resp.status().as_u16()),
        E::Tls(t) => Failure::Tls(t.to_string()),
        E::Io(io) => {
            let msg = io.to_string();
            match io.kind() {
                std::io::ErrorKind::ConnectionRefused
                | std::io::ErrorKind::HostUnreachable
                | std::io::ErrorKind::NetworkUnreachable => Failure::Refused,
                std::io::ErrorKind::TimedOut => Failure::Timeout,
                _ if msg.contains("failed to lookup")
                    || msg.contains("Name or service not known")
                    || msg.contains("No such host") =>
                {
                    Failure::Dns
                }
                _ => Failure::Other(msg),
            }
        }
        other => Failure::Other(other.to_string()),
    }
}

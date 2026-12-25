//! A stand-in for Herdr's API socket, behaving as 0.9.5 was seen to: one
//! request per connection, except `events.subscribe`, which stays open; a
//! subscription naming a missing pane is refused and closed; status events
//! only for the panes subscribed to.

use serde_json::{Value, json};
use std::{
    collections::BTreeMap,
    path::{Path, PathBuf},
    sync::{
        Arc, Mutex,
        atomic::{AtomicUsize, Ordering::Relaxed},
    },
};
use tokio::{
    io::{AsyncBufReadExt, AsyncWriteExt, BufReader},
    net::{UnixListener, UnixStream},
    sync::broadcast,
    task::JoinSet,
};

#[derive(Default)]
struct State {
    /// Pane id → the agent in it, as `agent.list` shows it.
    agents: Mutex<BTreeMap<String, Value>>,
    subscriptions: AtomicUsize,
    /// Anything asked for that a read-only client has no business with.
    refused: Mutex<Vec<String>>,
}

/// An event, or `None`: every subscription loses events.
type Pushed = Option<Value>;

pub struct FakeHerdr {
    socket: PathBuf,
    state: Arc<State>,
    events: broadcast::Sender<Pushed>,
    /// Dropped with it, ending every connection.
    server: Option<tokio::task::JoinHandle<()>>,
}

impl FakeHerdr {
    pub fn new(socket: &Path) -> Self {
        std::fs::create_dir_all(socket.parent().unwrap()).unwrap();
        let mut herdr = Self {
            socket: socket.into(),
            state: Arc::default(),
            events: broadcast::channel(64).0,
            server: None,
        };
        herdr.start();
        herdr
    }

    pub fn start(&mut self) {
        let _ = std::fs::remove_file(&self.socket);
        let listener = UnixListener::bind(&self.socket).unwrap();
        let (state, events) = (self.state.clone(), self.events.clone());
        self.server = Some(tokio::spawn(async move {
            let mut connections = JoinSet::new();
            while let Ok((stream, _)) = listener.accept().await {
                connections.spawn(serve(stream, state.clone(), events.subscribe()));
            }
        }));
    }

    /// The server goes away; its socket file stays, as after a crash.
    pub async fn stop(&mut self) {
        let server = self.server.take().unwrap();
        server.abort();
        let _ = server.await;
    }

    /// Sets an agent's state, starting the agent if it is new.
    pub fn set(&self, pane: &str, project: &str, status: &str) {
        let agent = json!({
            "terminal_id": format!("term_{pane}"), "pane_id": pane, "workspace_id": "w1",
            "tab_id": "w1:t1", "agent": "claude", "agent_status": status, "focused": false,
            "revision": 0, "cwd": "/secret/home",
            "foreground_cwd": format!("/secret/path/{project}"),
            "terminal_title": "secret title", "title": "secret title",
        });
        let new = self
            .state
            .agents
            .lock()
            .unwrap()
            .insert(pane.into(), agent)
            .is_none();
        if new {
            self.push(
                "pane_agent_detected",
                json!({"pane_id": pane, "agent": "claude"}),
            );
        }
        self.push(
            "pane.agent_status_changed",
            json!({"pane_id": pane, "workspace_id": "w1", "agent_status": status}),
        );
    }

    pub fn close(&self, pane: &str) {
        self.state.agents.lock().unwrap().remove(pane);
        self.push(
            "pane_closed",
            json!({"pane_id": pane, "workspace_id": "w1"}),
        );
    }

    /// Every subscriber fell behind: `events_lost`, and the stream ends.
    pub fn lose_events(&self) {
        let _ = self.events.send(None);
    }

    pub fn subscriptions(&self) -> usize {
        self.state.subscriptions.load(Relaxed)
    }

    /// Methods asked for other than the two that only read.
    pub fn refused(&self) -> Vec<String> {
        self.state.refused.lock().unwrap().clone()
    }

    fn push(&self, event: &str, data: Value) {
        let _ = self
            .events
            .send(Some(json!({"event": event, "data": data})));
    }
}

async fn serve(
    stream: UnixStream,
    state: Arc<State>,
    mut events: broadcast::Receiver<Pushed>,
) -> std::io::Result<()> {
    let mut stream = BufReader::new(stream);
    let mut line = String::new();
    stream.read_line(&mut line).await?;
    let request: Value = serde_json::from_str(&line)?;
    let id = &request["id"];
    let mut panes = Vec::new();
    let reply = match request["method"].as_str().unwrap_or_default() {
        "agent.list" => {
            let agents: Vec<Value> = state.agents.lock().unwrap().values().cloned().collect();
            json!({"id": id, "result": {"type": "agent_list", "agents": agents}})
        }
        "events.subscribe" => {
            let wanted = request["params"]["subscriptions"].as_array().unwrap();
            panes.extend(wanted.iter().filter_map(|s| s["pane_id"].as_str()));
            let agents = state.agents.lock().unwrap();
            match panes.iter().find(|pane| !agents.contains_key(**pane)) {
                Some(pane) => json!({"id": id, "error":
                    {"code": "pane_not_found", "message": format!("pane {pane} not found")}}),
                None => {
                    state.subscriptions.fetch_add(1, Relaxed);
                    json!({"id": id, "result": {"type": "subscription_started"}})
                }
            }
        }
        other => {
            state.refused.lock().unwrap().push(other.into());
            json!({"id": id, "error": {"code": "refused", "message": other}})
        }
    };
    let streams = reply["result"]["type"] == "subscription_started";
    stream.write_all(format!("{reply}\n").as_bytes()).await?;
    while streams && let Ok(event) = events.recv().await {
        let Some(event) = event else {
            let lost = json!({"id": id, "error": {"code": "events_lost", "message": "lost"}});
            stream.write_all(format!("{lost}\n").as_bytes()).await?;
            break;
        };
        let pane = event["data"]["pane_id"].as_str().unwrap_or_default();
        if event["event"] != "pane.agent_status_changed" || panes.contains(&pane) {
            stream.write_all(format!("{event}\n").as_bytes()).await?;
        }
    }
    Ok(())
}

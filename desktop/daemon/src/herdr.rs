//! The coding agents in Herdr (https://herdr.dev), for feature 4.13.
//!
//! Herdr's API is newline-delimited JSON on a Unix socket; `herdr api schema
//! --json` is the reference (checked with 0.9.5, protocol 22). It closes a
//! connection after answering one request, except for `events.subscribe`,
//! which stays open. Status events exist only per pane, and naming a pane
//! that is gone fails the whole subscription, so events are taken only as a
//! hint to read `agent.list` again, which is the truth: a new or gone agent
//! means a new subscription, followed by a fresh list.
//!
//! No Herdr, or none running, is normal: the sockets are looked for again,
//! each with its own backoff, and nothing is logged above debug.

use crate::{
    alerts::{AgentSource, Report, Seen, State},
    files::{home, xdg},
};
use anyhow::{Context, Result, bail};
use serde::Deserialize;
use serde_json::{Value, json};
use std::{
    collections::{BTreeSet, HashMap},
    future::Future,
    path::{Path, PathBuf},
    pin::Pin,
    time::{Duration, SystemTime},
};
use tokio::{
    io::{AsyncBufReadExt, AsyncWriteExt, BufReader, Lines},
    net::UnixStream,
    sync::mpsc,
    task::JoinSet,
    time::{Instant, timeout, timeout_at},
};
use tracing::{debug, info};

/// Between looks for sockets, and the first wait before a failed one is
/// tried again; doubles up to `MAX_BACKOFF`.
const RETRY: Duration = Duration::from_secs(2);
const MAX_BACKOFF: Duration = Duration::from_secs(30);
const REPLY_TIMEOUT: Duration = Duration::from_secs(5);
/// Events come in bursts (a run starting is several); one list answers all.
const BURST: Duration = Duration::from_millis(50);
/// The list is read again this often without any event, for changes that have
/// none (an agent that quit to its shell, a changed folder).
const REFRESH: Duration = Duration::from_secs(30);

/// Which sockets to follow.
enum Sockets {
    /// `HERDR_SOCKET_PATH`, or the session named by `HERDR_SESSION`.
    One(PathBuf),
    /// The default session's and every named session's, in Herdr's
    /// configuration folder.
    All(PathBuf),
}

pub struct Herdr {
    sockets: Sockets,
    retry: Duration,
}

impl Herdr {
    /// As Herdr's own clients resolve it, but without either variable every
    /// session is followed, not only the default one.
    pub fn from_env() -> Self {
        let config = xdg("XDG_CONFIG_HOME", ".config").join("herdr");
        let var = |name| std::env::var_os(name).filter(|value| !value.is_empty());
        let sockets = if let Some(path) = var("HERDR_SOCKET_PATH") {
            Sockets::One(path.into())
        } else if let Some(name) = var("HERDR_SESSION").filter(|name| name != "default") {
            Sockets::One(config.join("sessions").join(name).join("herdr.sock"))
        } else {
            Sockets::All(config)
        };
        Self {
            sockets,
            retry: RETRY,
        }
    }

    /// Follows every session in `config`, looking every `retry` (tests).
    pub fn in_dir(config: PathBuf, retry: Duration) -> Self {
        Self {
            sockets: Sockets::All(config),
            retry,
        }
    }

    /// The sockets there are now, and when each was made.
    fn sockets(&self) -> Vec<(PathBuf, SystemTime)> {
        let found = match &self.sockets {
            Sockets::One(path) => vec![path.clone()],
            Sockets::All(config) => {
                let named = std::fs::read_dir(config.join("sessions"));
                let named = named.into_iter().flatten().flatten();
                std::iter::once(config.join("herdr.sock"))
                    .chain(named.map(|session| session.path().join("herdr.sock")))
                    .collect()
            }
        };
        let made = |path: &PathBuf| path.metadata().and_then(|meta| meta.modified()).ok();
        found
            .into_iter()
            .filter_map(|path| made(&path).map(|at| (path, at)))
            .collect()
    }
}

impl AgentSource for Herdr {
    fn watch<'a>(
        &'a self,
        reports: mpsc::Sender<Report>,
    ) -> Pin<Box<dyn Future<Output = ()> + Send + 'a>> {
        Box::pin(async move {
            let mut following = JoinSet::new();
            // Socket → when it was made, and when it may be tried again and
            // the wait after that; `None` while it is followed.
            type Next = Option<(Instant, Duration)>;
            let mut tries: HashMap<PathBuf, (SystemTime, Next)> = HashMap::new();
            loop {
                for (socket, made) in self.sockets() {
                    let fresh = (made, Some((Instant::now(), self.retry)));
                    let known = tries.entry(socket.clone()).or_insert(fresh);
                    // A Herdr that crashed leaves its socket behind; the one
                    // started after it must not wait out that one's backoff.
                    if known.1.is_some() && known.0 != made {
                        *known = fresh;
                    }
                    let next = &mut known.1;
                    let Some((_, backoff)) = next.filter(|(at, _)| *at <= Instant::now()) else {
                        continue;
                    };
                    *next = None;
                    let reports = reports.clone();
                    following.spawn(async move {
                        let mut reached = false;
                        let end = follow(&socket, &reports, &mut reached).await;
                        if reached {
                            info!(socket = %socket.display(), "Herdr is gone: {end:#}");
                            let source = socket.display().to_string();
                            let gone = Report {
                                source,
                                agents: None,
                            };
                            let _ = reports.send(gone).await;
                        } else {
                            debug!(socket = %socket.display(), "no Herdr: {end:#}");
                        }
                        (socket, reached, backoff)
                    });
                }
                tokio::select! {
                    Some(Ok((socket, reached, backoff))) = following.join_next() => {
                        let wait = if reached { self.retry } else { backoff };
                        let after = (wait * 2).min(MAX_BACKOFF);
                        if let Some((_, next)) = tries.get_mut(&socket) {
                            *next = Some((Instant::now() + wait, after));
                        }
                    }
                    _ = tokio::time::sleep(self.retry) => {}
                }
            }
        })
    }
}

/// Reports the agents behind `socket` until the connection fails, and
/// returns why. `reached` is set once Herdr has answered.
async fn follow(
    socket: &Path,
    reports: &mpsc::Sender<Report>,
    reached: &mut bool,
) -> anyhow::Error {
    let result: Result<()> = async {
        let mut agents = list(socket).await?;
        loop {
            let panes = panes(&agents);
            let Some(mut events) = subscribe(socket, &panes).await? else {
                // A pane closed since the list.
                tokio::time::sleep(BURST).await;
                agents = list(socket).await?;
                continue;
            };
            if !*reached {
                info!(socket = %socket.display(), "following the agents in Herdr");
                *reached = true;
            }
            loop {
                // Read after subscribing, so no change falls in between.
                agents = list(socket).await?;
                let report = Report {
                    source: socket.display().to_string(),
                    agents: Some(seen(&agents).await),
                };
                reports.send(report).await?;
                if self::panes(&agents) != panes || !changed(&mut events).await? {
                    break;
                }
            }
        }
    }
    .await;
    result.err().unwrap_or_else(|| anyhow::anyhow!("ended"))
}

/// Waits until the list is worth reading again. False if the subscription
/// has to be made anew because Herdr dropped events.
async fn changed(events: &mut Lines<BufReader<UnixStream>>) -> Result<bool> {
    let mut until = Instant::now() + REFRESH;
    let mut first = true;
    // `next_line` keeps a half-read line when a timeout cancels it.
    while let Ok(line) = timeout_at(until, events.next_line()).await {
        let line = line?.context("the event stream ended")?;
        let event: Value = serde_json::from_str(&line)?;
        if let Some(error) = event.get("error") {
            if error["code"] == "events_lost" {
                return Ok(false);
            }
            bail!("Herdr: {}", error["message"]);
        }
        if first {
            until = Instant::now() + BURST;
            first = false;
        }
    }
    Ok(true)
}

/// The fields of Herdr's `AgentInfo` used here; titles, sessions and the
/// rest are not even read.
#[derive(Deserialize)]
struct Agent {
    /// Unlike `pane_id`, it stays when the pane moves to another workspace.
    terminal_id: String,
    pane_id: String,
    agent_status: Status,
    /// The name its user gave it.
    name: Option<String>,
    /// The kind: "claude", "codex".
    agent: Option<String>,
    foreground_cwd: Option<PathBuf>,
    cwd: Option<PathBuf>,
}

#[derive(Deserialize, Clone, Copy)]
#[serde(rename_all = "lowercase")]
enum Status {
    Working,
    Blocked,
    Done,
    Idle,
    #[serde(other)]
    Unknown,
}

fn panes(agents: &[Agent]) -> BTreeSet<String> {
    agents.iter().map(|agent| agent.pane_id.clone()).collect()
}

/// The agents as reported on: a project's name is all that is kept of a path.
async fn seen(agents: &[Agent]) -> Vec<Seen> {
    let folders: Vec<_> = agents
        .iter()
        .map(|agent| agent.foreground_cwd.clone().or(agent.cwd.clone()))
        .collect();
    let projects = tokio::task::spawn_blocking(move || {
        let home = home();
        let name = |folder: Option<PathBuf>| project(&folder.unwrap_or_default(), &home);
        folders.into_iter().map(name).collect::<Vec<_>>()
    });
    let projects = projects.await.unwrap_or_default();
    agents
        .iter()
        .zip(projects)
        .map(|(agent, project)| Seen {
            id: agent.terminal_id.clone(),
            name: agent
                .name
                .clone()
                .or(agent.agent.as_deref().map(capitalized))
                .unwrap_or_else(|| "Agent".into()),
            project,
            state: match agent.agent_status {
                Status::Working => State::Working,
                Status::Blocked => State::Blocked,
                Status::Done => State::Done,
                Status::Idle => State::Idle,
                Status::Unknown => State::Unknown,
            },
        })
        .collect()
}

fn capitalized(name: &str) -> String {
    let mut chars = name.chars();
    let first = chars.next().map(|c| c.to_uppercase().to_string());
    first.unwrap_or_default() + chars.as_str()
}

/// The name of the git repository `folder` is in (a home folder that is one,
/// for dotfiles, does not count), else of the folder itself.
fn project(folder: &Path, home: &Path) -> String {
    let root = folder
        .ancestors()
        .take_while(|dir| *dir != home)
        .find(|dir| dir.join(".git").exists());
    // The home folder's own name is the user's.
    if folder == home {
        return "~".into();
    }
    let name = root.unwrap_or(folder).file_name().unwrap_or_default();
    name.to_string_lossy().into_owned()
}

/// Opens a connection for one request; the reply is its first line.
async fn request(
    socket: &Path,
    method: &str,
    params: Value,
) -> Result<(Value, Lines<BufReader<UnixStream>>)> {
    let exchange = async {
        let mut stream = UnixStream::connect(socket).await?;
        let request = json!({"id": "omnilink", "method": method, "params": params});
        stream.write_all(format!("{request}\n").as_bytes()).await?;
        let mut lines = BufReader::new(stream).lines();
        let reply = lines.next_line().await?.context("no reply")?;
        anyhow::Ok((serde_json::from_str(&reply)?, lines))
    };
    timeout(REPLY_TIMEOUT, exchange)
        .await
        .context("no reply in time")?
}

async fn list(socket: &Path) -> Result<Vec<Agent>> {
    let (mut reply, _) = request(socket, "agent.list", json!({})).await?;
    if let Some(error) = reply.get("error") {
        bail!("agent.list: {}", error["message"]);
    }
    let agents = reply["result"]["agents"].take();
    serde_json::from_value(agents).context("agent.list")
}

/// Subscribes to the status of `panes` and to what adds, moves or removes an
/// agent. `None` if one of the panes is gone.
async fn subscribe(
    socket: &Path,
    panes: &BTreeSet<String>,
) -> Result<Option<Lines<BufReader<UnixStream>>>> {
    let lifecycle = [
        "pane.agent_detected",
        "pane.closed",
        "pane.exited",
        "pane.moved",
        "tab.closed",
        "workspace.closed",
    ];
    let subscriptions: Vec<Value> = lifecycle
        .iter()
        .map(|kind| json!({"type": kind}))
        .chain(
            panes
                .iter()
                .map(|pane| json!({"type": "pane.agent_status_changed", "pane_id": pane})),
        )
        .collect();
    let params = json!({"subscriptions": subscriptions});
    let (reply, events) = request(socket, "events.subscribe", params).await?;
    match reply.get("error") {
        None => Ok(Some(events)),
        Some(error) if error["code"] == "pane_not_found" => Ok(None),
        Some(error) => bail!("events.subscribe: {}", error["message"]),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn projects_are_names_not_paths() {
        let home = std::env::temp_dir().join(format!("omnilink-herdr-{}", std::process::id()));
        let repo = home.join("code/omnilink");
        std::fs::create_dir_all(repo.join("desktop/daemon")).unwrap();
        std::fs::create_dir_all(repo.join(".git")).unwrap();
        std::fs::create_dir_all(home.join("notes")).unwrap();
        // Dotfiles kept in git at home.
        std::fs::create_dir_all(home.join(".git")).unwrap();
        assert_eq!(project(&repo, &home), "omnilink");
        assert_eq!(project(&repo.join("desktop/daemon"), &home), "omnilink");
        assert_eq!(project(&home.join("notes"), &home), "notes");
        assert_eq!(project(&home, &home), "~");
        assert_eq!(project(Path::new(""), &home), "");
        std::fs::remove_dir_all(home).unwrap();
    }

    #[test]
    fn agents_from_herdr_0_9_5() {
        // As `agent.list` answered it, plus a state of the future.
        let agents = r#"[{"terminal_id": "term_663792d09f6a52", "agent": "claude",
            "agent_status": "done", "workspace_id": "w2", "tab_id": "w2:t1", "pane_id": "w2:p1",
            "focused": false, "state_change_seq": 4, "completion_seq": 4, "cwd": "/a",
            "foreground_cwd": "/a/b", "terminal_title": "secret", "revision": 0},
            {"terminal_id": "t2", "pane_id": "w2:p2", "agent_status": "pondering"}]"#;
        let agents: Vec<Agent> = serde_json::from_str(agents).unwrap();
        assert!(matches!(agents[0].agent_status, Status::Done));
        assert_eq!(agents[0].foreground_cwd, Some("/a/b".into()));
        assert!(matches!(agents[1].agent_status, Status::Unknown));
        assert_eq!(capitalized("claude"), "Claude");
    }
}

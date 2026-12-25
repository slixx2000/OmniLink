//! Feature 4.13: agent alerts, desktop → phone. Tells a phone when a coding
//! agent on this computer is blocked or has finished, and which agents there
//! are. Read-only: the phone can do nothing to an agent here.
//!
//! [`AgentSource`]s report the agents they see (`herdr`), [`Rules`] turns
//! that into settled states and alerts, and every phone that asked gets the
//! whole list (`AgentStates`) whenever it changed. An alert is part of its
//! agent's entry for as long as it is true, so a phone that was away gets
//! only what still holds, and one gone from the list is over.
//!
//! The waiting is done here because a phone with its screen off has no
//! reliable timers. What each user wants to hear about (kinds, shortest run,
//! muted projects) is decided on the phone.
//!
//! A phone is off until it sends `AgentAlertsSync{enabled: true}`, which it
//! does on every session. The agents are watched from the first phone's
//! request until the last one turns alerts off or is unpaired, also while
//! the phones are away: a run that finishes meanwhile is news to them.

use crate::{
    identity::hex,
    server::{Daemon, display_name},
};
use olp::v1::{self, AgentState as Wire};
use sha2::{Digest, Sha256};
use std::{
    collections::{BTreeMap, HashMap, HashSet},
    future::Future,
    pin::Pin,
    sync::{Arc, Mutex},
    time::Duration,
};
use tokio::{
    sync::mpsc,
    task::{AbortHandle, JoinSet},
    time::{Instant, sleep_until},
};
use tracing::{debug, info};

/// How long a state must last before it counts.
pub const SETTLE: Duration = Duration::from_secs(3);
/// Agents sent at most, far below what fits a frame.
const MAX_AGENTS: usize = 100;

/// Something that knows about coding agents on this computer.
pub trait AgentSource: Send + Sync {
    /// Sends a [`Report`] whenever its agents may have changed, until
    /// dropped. A source that is not installed or not running just waits.
    fn watch<'a>(
        &'a self,
        reports: mpsc::Sender<Report>,
    ) -> Pin<Box<dyn Future<Output = ()> + Send + 'a>>;
}

pub struct Report {
    /// Unique among everything that reports (a source may have several).
    pub source: String,
    /// Every agent there is now, or `None`: they are out of sight (the
    /// source stopped). The first list after that is where things stand, not
    /// news.
    pub agents: Option<Vec<Seen>>,
}

pub struct Seen {
    /// Unique within the source for as long as the agent runs.
    pub id: String,
    pub name: String,
    pub project: String,
    pub state: State,
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum State {
    Working,
    Blocked,
    /// Idle, not looked at yet.
    Done,
    Idle,
    /// The source cannot tell; never an alert.
    Unknown,
}

impl State {
    fn stopped(self) -> bool {
        matches!(self, State::Done | State::Idle)
    }
}

impl From<State> for Wire {
    fn from(state: State) -> Self {
        match state {
            State::Working => Wire::Working,
            State::Blocked => Wire::Blocked,
            State::Done => Wire::Done,
            State::Idle => Wire::Idle,
            State::Unknown => Wire::Unknown,
        }
    }
}

/// When the current run began. Being blocked is part of a run.
#[derive(Clone, Copy)]
enum Run {
    None,
    /// It was under way when we first looked.
    Unknown,
    Since(Instant),
}

struct Agent {
    name: String,
    project: String,
    /// What the source said last, and since when.
    latest: State,
    latest_at: Instant,
    /// The last one that was not `Unknown`: losing sight of an agent for a
    /// moment does not hide what it did.
    known: State,
    /// `latest` once it has lasted; what the phones are told.
    settled: State,
    /// `None` if it already was in that state when we first looked.
    settled_at: Option<Instant>,
    /// It stopped straight from working, not from being blocked.
    finished: bool,
    run: Run,
    /// The alert `settled` is worth: its id and the run's length in seconds.
    alert: Option<(String, i64)>,
}

/// The agents of every source and what is worth an alert.
struct Rules {
    settle: Duration,
    /// Source → agent id → agent.
    sources: BTreeMap<String, BTreeMap<String, Agent>>,
}

impl Rules {
    fn new(settle: Duration) -> Self {
        Self {
            settle,
            sources: BTreeMap::new(),
        }
    }

    fn observe(&mut self, report: Report, now: Instant) {
        let Some(seen) = report.agents else {
            self.sources.remove(&report.source);
            return;
        };
        let first_look = !self.sources.contains_key(&report.source);
        let agents = self.sources.entry(report.source).or_default();
        let ids: HashSet<&String> = seen.iter().map(|agent| &agent.id).collect();
        agents.retain(|id, _| ids.contains(id));
        for seen in seen {
            let agent = agents.entry(seen.id).or_insert_with(|| {
                // One that appears later is news: it settles from "unknown".
                let (state, run) = match (first_look, seen.state) {
                    (false, _) => (State::Unknown, Run::None),
                    (true, State::Working | State::Blocked) => (seen.state, Run::Unknown),
                    (true, _) => (seen.state, Run::None),
                };
                Agent {
                    name: String::new(),
                    project: String::new(),
                    latest: state,
                    latest_at: now,
                    known: state,
                    settled: state,
                    settled_at: None,
                    finished: false,
                    run,
                    alert: None,
                }
            });
            agent.name = display_name(&seen.name);
            agent.project = display_name(&seen.project);
            agent.see(seen.state, now);
        }
    }

    /// Settles every state that has lasted long enough.
    fn settle(&mut self, now: Instant) {
        for agent in self.sources.values_mut().flat_map(BTreeMap::values_mut) {
            if agent.latest != agent.settled && now >= agent.latest_at + self.settle {
                agent.settle();
            }
        }
    }

    /// When `settle` next has something to do.
    fn deadline(&self) -> Option<Instant> {
        let agents = self.sources.values().flat_map(BTreeMap::values);
        agents
            .filter(|agent| agent.latest != agent.settled)
            .map(|agent| agent.latest_at + self.settle)
            .min()
    }

    fn states(&self, now: Instant) -> v1::AgentStates {
        let agents = self.sources.iter().flat_map(|(source, agents)| {
            agents.iter().map(move |(id, agent)| {
                let (alert_id, ran_seconds) = agent.alert.clone().unwrap_or_default();
                v1::AgentStatus {
                    id: hex(&Sha256::digest(format!("{source}\n{id}"))[..8]),
                    name: agent.name.clone(),
                    project: agent.project.clone(),
                    state: Wire::from(agent.settled) as i32,
                    // At least 1: 0 means unknown.
                    state_seconds: agent
                        .settled_at
                        .map_or(0, |at| (now - at).as_secs().max(1) as i64),
                    alert_id,
                    ran_seconds,
                }
            })
        });
        v1::AgentStates {
            agents: agents.take(MAX_AGENTS).collect(),
        }
    }
}

impl Agent {
    fn see(&mut self, state: State, now: Instant) {
        if state == self.latest {
            return;
        }
        self.latest = state;
        self.latest_at = now;
        let before = match state {
            State::Unknown => self.known,
            _ => std::mem::replace(&mut self.known, state),
        };
        match state {
            State::Working => {
                if let Run::None = self.run {
                    self.run = Run::Since(now);
                }
            }
            State::Blocked => {}
            State::Done | State::Idle if before == state => {}
            // Out of "done" without working means it was looked at.
            State::Done | State::Idle => self.finished = before == State::Working,
            State::Unknown => {}
        }
        // Back before it counted: that never was a run of its own.
        if state == self.settled && state.stopped() {
            self.run = Run::None;
        }
    }

    fn settle(&mut self) {
        self.settled = self.latest;
        self.settled_at = Some(self.latest_at);
        let ran = match self.run {
            Run::Since(start) => (self.latest_at - start).as_secs().max(1) as i64,
            Run::None | Run::Unknown => 0,
        };
        let id = || hex(&crate::wire::random::<8>());
        self.alert = match self.settled {
            State::Blocked => Some((id(), 0)),
            State::Done | State::Idle if self.finished => Some((id(), ran)),
            _ => None,
        };
        if self.settled.stopped() {
            self.run = Run::None;
        }
    }
}

pub struct Alerts {
    /// See `Daemon::with_alerts`.
    pub(crate) sources: Vec<Arc<dyn AgentSource>>,
    pub(crate) settle: Duration,
    state: Mutex<Phones>,
    /// One `publish` at a time, so an older list never overtakes a newer.
    publishing: tokio::sync::Mutex<()>,
}

#[derive(Default)]
struct Phones {
    /// Phones with alerts on, connected or not.
    wanted: HashMap<String, Phone>,
    /// While any is.
    watching: Option<(AbortHandle, Arc<Mutex<Rules>>)>,
}

#[derive(Default)]
struct Phone {
    /// It has asked on its current session.
    asked: bool,
    /// The last list it got on that session.
    last: Option<v1::AgentStates>,
}

impl Default for Alerts {
    fn default() -> Self {
        Self {
            sources: vec![Arc::new(crate::herdr::Herdr::from_env())],
            settle: SETTLE,
            state: Mutex::default(),
            publishing: tokio::sync::Mutex::default(),
        }
    }
}

/// `AgentAlertsSync` from a connected device. Turning it on sends the
/// current list, also when it already was on.
pub async fn sync(daemon: &Arc<Daemon>, device_id: &str, message: v1::AgentAlertsSync) {
    info!(peer = %device_id, enabled = message.enabled, "agent alerts");
    if !message.enabled {
        return forget(daemon, device_id);
    }
    {
        let mut state = daemon.alerts.state.lock().unwrap();
        let phone = Phone {
            asked: true,
            last: None,
        };
        state.wanted.insert(device_id.into(), phone);
        if state.watching.is_none() {
            let rules = Arc::new(Mutex::new(Rules::new(daemon.alerts.settle)));
            let task = tokio::spawn(watch(daemon.clone(), rules.clone()));
            state.watching = Some((task.abort_handle(), rules));
        }
    }
    publish(daemon).await;
}

/// The device's session ended or a new one began: nothing is sent until it
/// asks again, but its agents stay watched.
pub fn away(daemon: &Daemon, device_id: &str) {
    // Unpaired by another process (`omnilinkd unpair`).
    if !daemon.registry.is_trusted(device_id) {
        return forget(daemon, device_id);
    }
    let mut state = daemon.alerts.state.lock().unwrap();
    if let Some(phone) = state.wanted.get_mut(device_id) {
        *phone = Phone::default();
    }
}

/// Turned off, or unpaired.
pub fn forget(daemon: &Daemon, device_id: &str) {
    let mut state = daemon.alerts.state.lock().unwrap();
    state.wanted.remove(device_id);
    if state.wanted.is_empty()
        && let Some((task, _)) = state.watching.take()
    {
        task.abort();
    }
}

/// Follows the sources; aborted by `forget`.
async fn watch(daemon: Arc<Daemon>, rules: Arc<Mutex<Rules>>) {
    let (sender, mut reports) = mpsc::channel(16);
    let mut sources = JoinSet::new();
    for source in daemon.alerts.sources.clone() {
        let sender = sender.clone();
        sources.spawn(async move { source.watch(sender).await });
    }
    loop {
        let deadline = rules.lock().unwrap().deadline();
        let settled = async {
            match deadline {
                Some(at) => sleep_until(at).await,
                None => std::future::pending().await,
            }
        };
        tokio::select! {
            // Never `None`: `sender` lives here.
            Some(report) = reports.recv() => rules.lock().unwrap().observe(report, Instant::now()),
            _ = settled => {}
        }
        rules.lock().unwrap().settle(Instant::now());
        publish(&daemon).await;
    }
}

/// Sends the current list to every connected phone that asked and does not
/// have it.
async fn publish(daemon: &Daemon) {
    let _one = daemon.alerts.publishing.lock().await;
    let (states, targets) = {
        let mut state = daemon.alerts.state.lock().unwrap();
        let Some((_, rules)) = &state.watching else {
            return;
        };
        let states = rules.lock().unwrap().states(Instant::now());
        // Time passing is not a change.
        let mut timeless = states.clone();
        timeless.agents.iter_mut().for_each(|a| a.state_seconds = 0);
        let targets: Vec<String> = state
            .wanted
            .iter_mut()
            .filter(|(_, phone)| phone.asked && phone.last.as_ref() != Some(&timeless))
            .map(|(id, phone)| {
                phone.last = Some(timeless.clone());
                id.clone()
            })
            .collect();
        (states, targets)
    };
    for id in targets {
        if let Err(error) = daemon.send_to(&id, &states).await {
            debug!(peer = %id, "agent states not sent: {error:#}");
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use State::*;

    /// One source, "s"; times are seconds since the start.
    struct Clock {
        rules: Rules,
        start: Instant,
    }

    impl Clock {
        /// Starts with `agents` already there.
        fn new(agents: &[(&str, State)]) -> Self {
            let mut clock = Self {
                rules: Rules::new(SETTLE),
                start: Instant::now(),
            };
            clock.at(0, agents);
            clock
        }

        /// The source reports `agents` at `seconds`; whatever was due before
        /// that has settled.
        fn at(&mut self, seconds: u64, agents: &[(&str, State)]) {
            let now = self.start + Duration::from_secs(seconds);
            self.rules.settle(now);
            let agents = agents.iter().map(|(id, state)| Seen {
                id: id.to_string(),
                name: "Claude".into(),
                project: id.to_string(),
                state: *state,
            });
            let agents = Some(agents.collect());
            let source = "s".into();
            self.rules.observe(Report { source, agents }, now);
            self.rules.settle(now);
        }

        /// Project → its alert as (state, id, run) at `seconds`.
        fn alert(&mut self, project: &str, seconds: u64) -> Option<(Wire, String, i64)> {
            let now = self.start + Duration::from_secs(seconds);
            self.rules.settle(now);
            let states = self.rules.states(now);
            let agent = states.agents.into_iter().find(|a| a.project == project)?;
            let state = agent.state();
            (!agent.alert_id.is_empty()).then_some((state, agent.alert_id, agent.ran_seconds))
        }
    }

    #[test]
    fn blocked_alerts_once_after_the_wait_and_clears_on_resume() {
        let mut clock = Clock::new(&[("a", Working)]);
        clock.at(10, &[("a", Blocked)]);
        assert_eq!(clock.alert("a", 12), None);
        let (state, id, _) = clock.alert("a", 13).unwrap();
        assert_eq!(state, Wire::Blocked);
        // The same alert however often the list is read.
        clock.at(20, &[("a", Blocked)]);
        assert_eq!(clock.alert("a", 60).unwrap().1, id);
        clock.at(70, &[("a", Working)]);
        assert_eq!(clock.alert("a", 73), None);
        // Blocked again is a new alert.
        clock.at(80, &[("a", Blocked)]);
        assert_ne!(clock.alert("a", 83).unwrap().1, id);
    }

    #[test]
    fn finished_says_how_long_the_run_took() {
        for stop in [Done, Idle] {
            let mut clock = Clock::new(&[("a", Idle)]);
            clock.at(10, &[("a", Working)]);
            // Blocked on the way: part of the run.
            clock.at(100, &[("a", Blocked)]);
            clock.at(200, &[("a", Working)]);
            clock.at(730, &[("a", stop)]);
            let (state, _, ran) = clock.alert("a", 733).unwrap();
            assert_eq!((state, ran), (stop.into(), 720));
            // The next run counts from its own start.
            clock.at(800, &[("a", Working)]);
            assert_eq!(clock.alert("a", 803), None);
            clock.at(860, &[("a", stop)]);
            assert_eq!(clock.alert("a", 863).unwrap().2, 60);
        }
    }

    #[test]
    fn flapping_is_not_an_alert() {
        let mut clock = Clock::new(&[("a", Working)]);
        for i in 0..10 {
            let stop = [Blocked, Done, Idle, Unknown][i as usize % 4];
            clock.at(10 + i * 4, &[("a", stop)]);
            clock.at(12 + i * 4, &[("a", Working)]);
        }
        assert_eq!(clock.alert("a", 100), None);
        // Nor does it alert again while the alert stands.
        clock.at(110, &[("a", Blocked)]);
        let before = clock.alert("a", 113);
        assert!(before.is_some());
        clock.at(120, &[("a", Working)]);
        clock.at(121, &[("a", Blocked)]);
        assert_eq!(clock.alert("a", 200), before);
    }

    #[test]
    fn what_was_there_already_is_no_news() {
        let there = [("b", Blocked), ("d", Done), ("w", Working)];
        let mut clock = Clock::new(&there);
        for project in ["b", "d", "w"] {
            assert_eq!(clock.alert(project, 60), None);
        }
        let now = clock.start + Duration::from_secs(60);
        let states = clock.rules.states(now).agents;
        assert!(states.iter().all(|agent| agent.state_seconds == 0));

        // The run under way does finish; nobody knows how long it took.
        clock.at(70, &[("b", Blocked), ("d", Done), ("w", Done)]);
        assert_eq!(clock.alert("w", 73).unwrap().2, 0);

        // The source restarts: a first look again.
        let (source, agents) = ("s".into(), None);
        clock.rules.observe(Report { source, agents }, now);
        assert_eq!(clock.alert("w", 74), None);
        clock.at(80, &there);
        assert_eq!(clock.alert("b", 90), None);

        // An agent that starts later and is blocked at once is news.
        clock.at(100, &[("new", Blocked)]);
        assert!(clock.alert("new", 103).is_some());
        assert_eq!(clock.rules.states(now).agents.len(), 1);
    }

    #[test]
    fn stopping_without_working_is_not_finishing() {
        let mut clock = Clock::new(&[("a", Working)]);
        // The user said no.
        clock.at(10, &[("a", Blocked)]);
        clock.at(20, &[("a", Idle)]);
        assert_eq!(clock.alert("a", 30), None);
        // Looked at on the desktop: the alert has done its work.
        clock.at(40, &[("a", Working)]);
        clock.at(50, &[("a", Done)]);
        assert!(clock.alert("a", 53).is_some());
        clock.at(60, &[("a", Idle)]);
        assert_eq!(clock.alert("a", 63), None);
        clock.at(70, &[("a", Working)]);
        clock.at(80, &[("a", Unknown)]);
        assert_eq!(clock.alert("a", 90), None);
        // It was working when last seen.
        clock.at(100, &[("a", Done)]);
        assert_eq!(clock.alert("a", 103).unwrap().2, 30);
    }

    #[test]
    fn two_agents_alert_apart() {
        let mut clock = Clock::new(&[("a", Working), ("b", Working)]);
        clock.at(10, &[("a", Blocked), ("b", Working)]);
        clock.at(12, &[("a", Blocked), ("b", Done)]);
        assert!(clock.alert("a", 13).is_some());
        assert_eq!(clock.alert("b", 13), None);
        let a = clock.alert("a", 15);
        assert_ne!(a.clone().unwrap().1, clock.alert("b", 15).unwrap().1);
        clock.at(20, &[("a", Blocked), ("b", Working)]);
        assert_eq!(clock.alert("a", 23), a);
        assert_eq!(clock.alert("b", 23), None);
    }
}

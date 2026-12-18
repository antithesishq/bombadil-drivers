use std::{
    collections::{HashMap, HashSet, VecDeque},
    sync::{Arc, Condvar, Mutex, mpsc},
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

use anyhow::{Context, Result, ensure};
use atspi::{
    AccessibilityConnection as A11yConn, CacheItem, CoordType,
    Interface as Ifc, InterfaceSet, LegacyCacheItem, Role, State as St,
    StateSet,
    zbus::{
        Connection, MessageStream,
        message::Type as MsgType,
        zvariant::{OwnedObjectPath, OwnedValue},
    },
};
use futures::StreamExt;
use tokio::{runtime::Runtime, sync::oneshot, time::timeout};

use crate::model::{Node, Segment, Selector};

const IO_TO: Duration = Duration::from_secs(6);
const MAX_DEPTH: usize = 64;
const MAX_NODES: usize = 4096;
const MAX_ACTIONS: usize = 64;
const MAX_TEXT_CHARS: usize = 4096;
const REG: &str = "org.a11y.atspi.Registry";
const DBUS: &str = "org.freedesktop.DBus";
const ACC: &str = "org.a11y.atspi.Accessible";
const PROPS: &str = "org.freedesktop.DBus.Properties";

#[derive(Clone, Copy, PartialEq, Eq)]
enum CacheMode {
    Unknown,
    Modern,
    Legacy,
    Walk,
}

struct WatchState {
    dirty: bool,
    alive: bool,
}

struct Watch {
    mu: Mutex<WatchState>,
    cv: Condvar,
}

struct WatcherHandle {
    watch: Arc<Watch>,
    stop: Option<oneshot::Sender<()>>,
    thread: Option<JoinHandle<()>>,
}

impl Drop for WatcherHandle {
    fn drop(&mut self) {
        let _ = self.stop.take();
        if let Some(t) = self.thread.take() {
            let _ = t.join();
        }
    }
}

type NodeKey = (String, String);
type CachedActions = (Role, InterfaceSet, Vec<String>);

struct RootState {
    mode: CacheMode,
    attached_at: Instant,
    toolkit: String,
    stale_checks: u8,
    last_check: Instant,
    last_cache_len: usize,
}

struct A11yState {
    conn: A11yConn,
    resolved_pids: Vec<u32>,
    roots: Vec<NodeKey>,
    root_state: HashMap<NodeKey, RootState>,
    force_walk: bool,
    cache: HashMap<NodeKey, CachedActions>,
    watch: Option<WatcherHandle>,
}

/// Pure black-box Linux AT-SPI2 / D-Bus observer (`Cache.GetItems` + BFS walk).
pub struct Accessibility {
    rt: Runtime,
    st: A11yState,
}

macro_rules! dbus {
    ($b:expr, $d:expr, $p:expr, $i:expr, $m:expr, $a:expr) => {
        $b.call_method(Some($d), $p, Some($i), $m, $a)
            .await?
            .body()
            .deserialize()?
    };
}

impl Accessibility {
    pub fn invalidate_all(&mut self) {
        self.st.resolved_pids.clear();
        self.st.roots.clear();
        self.st.root_state.clear();
        self.st.cache.clear();
    }

    pub fn invalidate_roots(&mut self) {
        self.st.resolved_pids.clear();
        self.st.roots.clear();
    }

    pub fn drain_events(&mut self) {
        if let Some(w) = &self.st.watch {
            w.watch.mu.lock().unwrap_or_else(|e| e.into_inner()).dirty = false;
        }
    }

    pub fn has_watcher(&self) -> bool {
        self.st.watch.as_ref().is_some_and(|w| {
            w.watch.mu.lock().unwrap_or_else(|e| e.into_inner()).alive
        })
    }

    pub fn connect() -> Result<Self> {
        Self::connect_at(None)
    }

    pub fn connect_to(bus_addr: &str) -> Result<Self> {
        Self::connect_at(Some(bus_addr))
    }

    fn connect_at(bus_addr: Option<&str>) -> Result<Self> {
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?;
        let force_walk =
            std::env::var_os("BOMBADIL_LINUX_NO_ATSPI_CACHE").is_some();
        let conn = rt.block_on(async {
            timeout(IO_TO, open_a11y_conn(bus_addr))
                .await
                .context("AT-SPI timeout")?
        })?;
        let watch = spawn_watcher(bus_addr.map(str::to_owned))
            .inspect_err(|e| {
                eprintln!("[bombadil-linux] AT-SPI watcher off ({e:#})")
            })
            .ok();
        let st = A11yState {
            conn,
            resolved_pids: Vec::new(),
            roots: Vec::new(),
            root_state: HashMap::new(),
            force_walk,
            cache: HashMap::new(),
            watch,
        };
        Ok(Self { rt, st })
    }

    pub fn wait_for_event(&self, max_wait: Duration) -> bool {
        let Some(w) = &self.st.watch else {
            thread::sleep(max_wait);
            return false;
        };
        let mut g = w.watch.mu.lock().unwrap_or_else(|e| e.into_inner());
        if !g.alive {
            drop(g);
            thread::sleep(max_wait);
            return false;
        }
        if g.dirty {
            g.dirty = false;
            return true;
        }
        let dl = Instant::now() + max_wait;
        while !g.dirty && g.alive {
            let rem = dl.saturating_duration_since(Instant::now());
            if rem.is_zero() {
                return false;
            }
            let (ng, res) = w
                .watch
                .cv
                .wait_timeout(g, rem)
                .unwrap_or_else(|e| e.into_inner());
            g = ng;
            if res.timed_out() && !g.dirty {
                return false;
            }
        }
        if g.dirty {
            drop(g);
            thread::sleep(Duration::from_micros(150));
            w.watch.mu.lock().unwrap_or_else(|e| e.into_inner()).dirty = false;
            true
        } else {
            drop(g);
            let rem = dl.saturating_duration_since(Instant::now());
            if !rem.is_zero() {
                thread::sleep(rem);
            }
            false
        }
    }

    pub fn nodes(&mut self, pid: u32) -> Result<Vec<Node>> {
        self.nodes_for_pids(&[pid])
    }

    pub fn nodes_for_pids(&mut self, pids: &[u32]) -> Result<Vec<Node>> {
        let mut uniq = pids.to_vec();
        uniq.sort_unstable();
        uniq.dedup();
        self.rt
            .block_on(async { timeout(IO_TO, self.st.nodes(&uniq)).await })
            .context("AT-SPI timeout")?
    }
}

impl A11yState {
    async fn nodes(&mut self, pids: &[u32]) -> Result<Vec<Node>> {
        for i in 0..3 {
            let res = self.nodes_once(pids).await;
            if i == 2 || !res.as_ref().err().is_some_and(is_stale) {
                return res;
            }
            self.resolved_pids.clear();
            self.roots.clear();
            self.root_state.clear();
            self.cache.clear();
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        unreachable!()
    }

    async fn resolve_apps(&mut self, pids: &[u32]) -> Result<Vec<NodeKey>> {
        if !self.roots.is_empty() && self.resolved_pids == pids {
            return Ok(self.roots.clone());
        }
        let b = self.conn.connection();
        let p = "/org/a11y/atspi/accessible/root";
        let kids: Vec<(String, OwnedObjectPath)> =
            dbus!(b, REG, p, ACC, "GetChildren", &());
        let mut roots = Vec::new();
        for (name, path) in kids {
            if name.is_empty() {
                continue;
            }
            let dp = "/org/freedesktop/DBus";
            let m = "GetConnectionUnixProcessID";
            let r = b
                .call_method(Some(DBUS), dp, Some(DBUS), m, &(name.as_str(),))
                .await;
            if let Some(pid) =
                r.ok().and_then(|v| v.body().deserialize::<u32>().ok())
                && pids.contains(&pid)
            {
                let key = (name, path.as_str().to_owned());
                if !roots.contains(&key) {
                    roots.push(key);
                }
            }
        }
        ensure!(
            !roots.is_empty(),
            "expected >= 1 AT-SPI app for PIDs {pids:?}"
        );
        let active: HashSet<_> = roots.iter().cloned().collect();
        self.root_state.retain(|k, _| active.contains(k));
        let now = Instant::now();
        for key in &roots {
            if self.root_state.contains_key(key) {
                continue;
            }
            let mut mode = if self.force_walk {
                CacheMode::Walk
            } else {
                CacheMode::Unknown
            };
            let toolkit = b
                .call_method(
                    Some(key.0.as_str()),
                    key.1.as_str(),
                    Some(PROPS),
                    "Get",
                    &("org.a11y.atspi.Application", "ToolkitName"),
                )
                .await
                .ok()
                .and_then(|m| m.body().deserialize::<OwnedValue>().ok())
                .and_then(|v| String::try_from(v).ok())
                .unwrap_or_default()
                .to_ascii_lowercase();
            // Chromium/Electron's Cache.GetItems freezes if queried before the
            // renderer finishes building its a11y tree; detect via ToolkitName.
            if toolkit.contains("chrom") || toolkit.contains("electron") {
                mode = CacheMode::Walk;
            }
            self.root_state.insert(
                key.clone(),
                RootState {
                    mode,
                    attached_at: now,
                    toolkit,
                    stale_checks: 0,
                    last_check: now,
                    last_cache_len: 0,
                },
            );
        }
        if self.roots != roots {
            self.cache.clear();
        }
        self.resolved_pids = pids.to_vec();
        self.roots = roots.clone();
        Ok(roots)
    }

    async fn read_entries(&mut self, root_key: &NodeKey) -> Result<Vec<Raw>> {
        let (bn, root) = (root_key.0.as_str(), root_key.1.as_str());
        let b = self.conn.connection();
        let mode = self
            .root_state
            .get(root_key)
            .map_or(CacheMode::Walk, |s| s.mode);
        if mode == CacheMode::Walk {
            return walk_tree(b, bn, root).await;
        }
        let (cp, ci) = ("/org/a11y/atspi/cache", "org.a11y.atspi.Cache");
        let msg = match b
            .call_method(Some(bn), cp, Some(ci), "GetItems", &())
            .await
        {
            Ok(m) => m,
            Err(e) => {
                let err = anyhow::Error::from(e);
                if is_bus_dead(&err) {
                    return Err(err);
                }
                if let Some(rs) = self.root_state.get_mut(root_key) {
                    rs.mode = CacheMode::Walk;
                }
                return walk_tree(b, bn, root).await;
            }
        };
        let body = msg.body();
        let mut next_mode = mode;
        let parsed = match mode {
            CacheMode::Modern => body
                .deserialize::<Vec<CacheItem>>()
                .map_err(anyhow::Error::from)
                .and_then(|items| build_modern(bn, root, items)),
            CacheMode::Legacy => body
                .deserialize::<Vec<LegacyCacheItem>>()
                .map_err(anyhow::Error::from)
                .and_then(|items| build_legacy(bn, root, items)),
            CacheMode::Unknown => {
                if let Ok(items) = body.deserialize::<Vec<CacheItem>>() {
                    next_mode = CacheMode::Modern;
                    build_modern(bn, root, items)
                } else if let Ok(items) =
                    body.deserialize::<Vec<LegacyCacheItem>>()
                {
                    next_mode = CacheMode::Legacy;
                    build_legacy(bn, root, items)
                } else {
                    Err(anyhow::anyhow!("unsupported AT-SPI cache format"))
                }
            }
            CacheMode::Walk => unreachable!(),
        };
        if let Some(rs) = self.root_state.get_mut(root_key) {
            rs.mode = next_mode;
        }
        let entries = match parsed {
            Ok(e) => e,
            Err(e) if is_stale(&e) => return Err(e),
            Err(e) => {
                let (elapsed, is_qt) = self
                    .root_state
                    .get(root_key)
                    .map_or((Duration::MAX, false), |s| {
                        (s.attached_at.elapsed(), s.toolkit.contains("qt"))
                    });
                // Qt 6's legacy GetItems stays empty; switch immediately when
                // toolkit is Qt, and retry other toolkits briefly on startup.
                let retry_window = if is_qt {
                    Duration::ZERO
                } else {
                    Duration::from_millis(500)
                };
                if matches!(next_mode, CacheMode::Modern | CacheMode::Legacy)
                    && elapsed < retry_window
                {
                    return walk_tree(b, bn, root).await;
                }
                eprintln!("[bombadil-linux] AT-SPI cache fallback ({e:#})");
                if let Some(rs) = self.root_state.get_mut(root_key) {
                    rs.mode = CacheMode::Walk;
                }
                return walk_tree(b, bn, root).await;
            }
        };
        // Exponentially backed-off cross-check (3s, 6s, 12s, 24s, 30s...) when
        // cache size is static and has no DocumentWeb, catching slow-loading
        // webviews or stale caches without penalizing GTK4's omitted panels.
        let has_web = |es: &[Raw]| es.iter().any(|e| e.3 == Role::DocumentWeb);
        let should_check = self.root_state.get(root_key).is_some_and(|rs| {
            let interval =
                Duration::from_secs((3u64 << rs.stale_checks.min(3)).min(30));
            !has_web(&entries) && rs.last_check.elapsed() >= interval
        });
        if should_check {
            let static_len =
                self.root_state.get_mut(root_key).is_some_and(|rs| {
                    rs.last_check = Instant::now();
                    let same = entries.len() == rs.last_cache_len;
                    if same {
                        rs.stale_checks = rs.stale_checks.saturating_add(1);
                    }
                    same
                });
            if static_len
                && let Ok(walked) = walk_tree(b, bn, root).await
                && has_web(&walked)
            {
                eprintln!(
                    "[bombadil-linux] AT-SPI cache stale ({} vs {} nodes); using tree walk",
                    entries.len(),
                    walked.len()
                );
                if let Some(rs) = self.root_state.get_mut(root_key) {
                    rs.mode = CacheMode::Walk;
                }
                return Ok(walked);
            }
        }
        if let Some(rs) = self.root_state.get_mut(root_key) {
            rs.last_cache_len = entries.len();
        }
        Ok(entries)
    }

    async fn nodes_once(&mut self, pids: &[u32]) -> Result<Vec<Node>> {
        let roots = self.resolve_apps(pids).await?;
        let mut entries = Vec::new();
        for (idx, root_key) in roots.iter().enumerate() {
            match self.read_entries(root_key).await {
                Ok(mut es) => {
                    if roots.len() > 1 {
                        // Disambiguate Application roots if a PID has multiple.
                        for e in &mut es {
                            if let Some(first) = e.2.first_mut() {
                                first.index = Some(idx as u32);
                            }
                        }
                    }
                    let rem = MAX_NODES.saturating_sub(entries.len());
                    entries.extend(es.into_iter().take(rem));
                }
                Err(e) if roots.len() == 1 || is_stale(&e) => return Err(e),
                Err(_) => continue,
            }
        }
        let b = self.conn.connection();
        let futs = entries.into_iter().map(|e| {
            let cached = self
                .cache
                .get(&(e.0.clone(), e.1.clone()))
                .filter(|(r, ifc, _)| *r == e.3 && *ifc == e.5)
                .map(|(_, _, a)| a.clone());
            hydrate_one(b, cached, e)
        });
        let out: Vec<_> = futures::stream::iter(futs)
            .buffered(64)
            .collect::<Vec<_>>()
            .await
            .into_iter()
            .collect::<Result<_>>()?;
        self.cache = HashMap::with_capacity(out.len());
        Ok(out
            .into_iter()
            .map(|(k, r, ifc, a, n)| {
                self.cache.insert(k, (r, ifc, a));
                n
            })
            .collect())
    }
}

async fn open_a11y_conn(bus_addr: Option<&str>) -> Result<A11yConn> {
    match bus_addr {
        Some(raw) => {
            let addr: atspi::zbus::Address = raw
                .parse()
                .with_context(|| format!("invalid AT-SPI address {raw:?}"))?;
            A11yConn::from_address(addr)
                .await
                .map_err(anyhow::Error::from)
        }
        None => A11yConn::new().await.map_err(anyhow::Error::from),
    }
}

fn spawn_watcher(bus_addr: Option<String>) -> Result<WatcherHandle> {
    let watch = Arc::new(Watch {
        mu: Mutex::new(WatchState {
            dirty: false,
            alive: true,
        }),
        cv: Condvar::new(),
    });
    let (ready_tx, ready_rx) = mpsc::sync_channel::<Result<()>>(1);
    let (stop_tx, stop_rx) = oneshot::channel::<()>();
    let w = watch.clone();
    let thread = thread::Builder::new()
        .name("atspi-watch".into())
        .spawn(move || {
            let res = (|| -> Result<()> {
                let rt = tokio::runtime::Builder::new_current_thread()
                    .enable_all()
                    .build()?;
                rt.block_on(run_watcher(w.clone(), bus_addr, ready_tx, stop_rx))
            })();
            if res.is_err() {
                let mut g = w.mu.lock().unwrap_or_else(|e| e.into_inner());
                g.alive = false;
                w.cv.notify_all();
            }
        })
        .context("spawn AT-SPI watcher thread")?;
    match ready_rx.recv_timeout(IO_TO) {
        Ok(Ok(())) => Ok(WatcherHandle {
            watch,
            stop: Some(stop_tx),
            thread: Some(thread),
        }),
        Ok(Err(e)) => {
            drop(stop_tx);
            let _ = thread.join();
            Err(e)
        }
        Err(_) => {
            drop(stop_tx);
            anyhow::bail!("AT-SPI watcher timeout")
        }
    }
}

async fn run_watcher(
    w: Arc<Watch>,
    bus_addr: Option<String>,
    ready_tx: mpsc::SyncSender<Result<()>>,
    mut stop_rx: oneshot::Receiver<()>,
) -> Result<()> {
    let init = async {
        let ev = timeout(IO_TO, open_a11y_conn(bus_addr.as_deref()))
            .await
            .context("AT-SPI watcher connect timeout")??;
        let b = ev.connection().clone();
        let (rp, dp) = ("/org/a11y/atspi/registry", "/org/freedesktop/DBus");
        for (e, ifc) in [("object:", "Object"), ("window:", "Window")] {
            timeout(
                IO_TO,
                b.call_method(Some(REG), rp, Some(REG), "RegisterEvent", &(e,)),
            )
            .await
            .with_context(|| format!("RegisterEvent({e}) timeout"))?
            .with_context(|| format!("RegisterEvent({e})"))?;
            let r =
                format!("type='signal',interface='org.a11y.atspi.Event.{ifc}'");
            timeout(
                IO_TO,
                b.call_method(Some(DBUS), dp, Some(DBUS), "AddMatch", &(r,)),
            )
            .await
            .with_context(|| format!("AddMatch({ifc}) timeout"))?
            .with_context(|| format!("AddMatch({ifc})"))?;
        }
        Ok::<_, anyhow::Error>((ev, b))
    }
    .await;
    let (_ev, b) = match init {
        Ok(pair) => {
            let _ = ready_tx.send(Ok(()));
            pair
        }
        Err(e) => {
            let _ = ready_tx.send(Err(anyhow::anyhow!("{e:#}")));
            return Err(e);
        }
    };
    let mut s = MessageStream::from(&b);
    loop {
        let msg = tokio::select! {
            _ = &mut stop_rx => break,
            next = s.next() => match next {
                Some(Ok(msg)) => msg,
                _ => break,
            },
        };
        let h = msg.header();
        let ifc = h.interface().map(|i| i.as_str());
        let win = ifc == Some("org.a11y.atspi.Event.Window");
        if h.message_type() != MsgType::Signal
            || (!win && ifc != Some("org.a11y.atspi.Event.Object"))
        {
            continue;
        }
        let mut g = w.mu.lock().unwrap_or_else(|e| e.into_inner());
        g.dirty = true;
        w.cv.notify_all();
    }
    let mut g = w.mu.lock().unwrap_or_else(|e| e.into_inner());
    g.alive = false;
    w.cv.notify_all();
    Ok(())
}

type Raw = (String, String, Selector, Role, StateSet, InterfaceSet);
type Meta = (String, Role, StateSet, InterfaceSet);

fn is_interactive_role(role: Role) -> bool {
    matches!(
        role,
        Role::Button
            | Role::ToggleButton
            | Role::CheckBox
            | Role::RadioButton
            | Role::MenuItem
            | Role::CheckMenuItem
            | Role::RadioMenuItem
            | Role::ComboBox
            | Role::Entry
            | Role::PasswordText
            | Role::Text
            | Role::Link
            | Role::PageTab
            | Role::ListItem
            | Role::TreeItem
            | Role::Slider
            | Role::SpinButton
    )
}

fn disambiguate_siblings(segs: &mut [Segment]) {
    let mut counts: HashMap<(&str, &str), u32> = HashMap::new();
    for s in segs.iter() {
        *counts
            .entry((s.role.as_str(), s.name.as_str()))
            .or_insert(0) += 1;
    }
    let dups: HashSet<(String, String)> = counts
        .into_iter()
        .filter(|(_, c)| *c > 1)
        .map(|((r, n), _)| (r.to_owned(), n.to_owned()))
        .collect();
    if dups.is_empty() {
        return;
    }
    let mut next: HashMap<(String, String), u32> = HashMap::new();
    for s in segs.iter_mut() {
        let key = (s.role.clone(), s.name.clone());
        if dups.contains(&key) {
            let idx = next.entry(key).or_insert(0);
            s.index = Some(*idx);
            *idx += 1;
        }
    }
}

fn assemble_bfs(
    root: NodeKey,
    by_p: HashMap<NodeKey, Meta>,
    kids: HashMap<NodeKey, Vec<NodeKey>>,
) -> Result<Vec<Raw>> {
    let Some(rm) = by_p.get(&root) else {
        anyhow::bail!("AT-SPI cache missing root {}", root.1);
    };
    ensure!(!rm.2.contains(St::Defunct), "AT-SPI became defunct");
    let root_seg = Segment {
        role: format!("{:?}", rm.1),
        name: rm.0.clone(),
        index: None,
    };
    let mut q = VecDeque::from([(root.clone(), vec![root_seg])]);
    let (mut seen, mut out) = (
        HashSet::with_capacity(by_p.len()),
        Vec::with_capacity(by_p.len().min(MAX_NODES)),
    );
    seen.insert(root);
    while let Some((key, sel)) = q.pop_front() {
        if out.len() >= MAX_NODES {
            break;
        }
        let Some((_, role, states, ifaces)) = by_p.get(&key) else {
            continue;
        };
        if sel.len() > 1 && states.contains(St::Defunct) {
            continue;
        }
        if sel.len() < MAX_DEPTH
            && let Some(cs) = kids.get(&key)
        {
            let mut valid = Vec::new();
            let mut segs = Vec::new();
            for c in cs {
                if !seen.insert(c.clone()) {
                    continue;
                }
                let Some((cname, crole, cstates, _)) = by_p.get(c) else {
                    continue;
                };
                if cstates.contains(St::Defunct) {
                    continue;
                }
                valid.push(c.clone());
                segs.push(Segment {
                    role: format!("{crole:?}"),
                    name: cname.clone(),
                    index: None,
                });
            }
            disambiguate_siblings(&mut segs);
            for (c, seg) in valid.into_iter().zip(segs) {
                let mut csel = sel.clone();
                csel.push(seg);
                q.push_back((c, csel));
            }
        }
        out.push((key.0, key.1, sel, *role, *states, *ifaces));
    }
    Ok(out)
}

fn norm_bus<'a>(name: Option<&'a str>, fallback: &'a str) -> String {
    match name {
        Some(s) if !s.is_empty() => s.to_owned(),
        _ => fallback.to_owned(),
    }
}

fn build_modern(
    bus: &str,
    root: &str,
    items: Vec<CacheItem>,
) -> Result<Vec<Raw>> {
    let mut by_p = HashMap::with_capacity(items.len());
    let mut raw_k: HashMap<NodeKey, Vec<(i32, NodeKey)>> = HashMap::new();
    for it in items {
        let key = (
            norm_bus(it.object.name_as_str(), bus),
            it.object.path_as_str().to_owned(),
        );
        let par = (
            norm_bus(it.parent.name_as_str(), bus),
            it.parent.path_as_str().to_owned(),
        );
        if par != key && !par.1.is_empty() {
            raw_k.entry(par).or_default().push((it.index, key.clone()));
        }
        by_p.insert(key, (it.short_name, it.role, it.states, it.ifaces));
    }
    let kids = raw_k
        .into_iter()
        .map(|(k, mut v)| {
            v.sort_by_key(|(i, _)| *i);
            (k, v.into_iter().map(|(_, c)| c).collect())
        })
        .collect();
    assemble_bfs((bus.to_owned(), root.to_owned()), by_p, kids)
}

fn build_legacy(
    bus: &str,
    root: &str,
    items: Vec<LegacyCacheItem>,
) -> Result<Vec<Raw>> {
    let mut by_p = HashMap::with_capacity(items.len());
    let mut kids: HashMap<NodeKey, Vec<NodeKey>> = HashMap::new();
    for it in items {
        let key = (
            norm_bus(it.object.name_as_str(), bus),
            it.object.path_as_str().to_owned(),
        );
        let par = (
            norm_bus(it.parent.name_as_str(), bus),
            it.parent.path_as_str().to_owned(),
        );
        let cs: Vec<NodeKey> = it
            .children
            .into_iter()
            .map(|c| {
                (
                    norm_bus(c.name_as_str(), &key.0),
                    c.path_as_str().to_owned(),
                )
            })
            .filter(|c| c != &key)
            .collect();
        if !cs.is_empty() {
            kids.insert(key.clone(), cs);
        }
        if par != key && !par.1.is_empty() {
            let e = kids.entry(par).or_default();
            if !e.contains(&key) {
                e.push(key.clone());
            }
        }
        by_p.insert(key, (it.short_name, it.role, it.states, it.ifaces));
    }
    let root_key = (bus.to_owned(), root.to_owned());
    if !by_p.contains_key(&root_key) && kids.contains_key(&root_key) {
        by_p.insert(
            root_key.clone(),
            (
                String::new(),
                Role::Application,
                StateSet::empty(),
                InterfaceSet::empty(),
            ),
        );
    }
    assemble_bfs(root_key, by_p, kids)
}

async fn fetch_node_meta(
    bus: &Connection,
    d: &str,
    ps: &str,
) -> Result<(String, Role, StateSet, InterfaceSet, Vec<NodeKey>)> {
    let (nv, role, st, ifc, cs): (
        OwnedValue,
        Role,
        StateSet,
        InterfaceSet,
        Vec<(String, OwnedObjectPath)>,
    ) = tokio::try_join!(
        async {
            Ok::<_, anyhow::Error>(dbus!(
                bus,
                d,
                ps,
                PROPS,
                "Get",
                &(ACC, "Name")
            ))
        },
        async {
            Ok::<_, anyhow::Error>(dbus!(bus, d, ps, ACC, "GetRole", &()))
        },
        async {
            Ok::<_, anyhow::Error>(dbus!(bus, d, ps, ACC, "GetState", &()))
        },
        async {
            Ok::<_, anyhow::Error>(dbus!(bus, d, ps, ACC, "GetInterfaces", &()))
        },
        async {
            Ok::<_, anyhow::Error>(dbus!(bus, d, ps, ACC, "GetChildren", &()))
        },
    )?;
    let name = String::try_from(nv).unwrap_or_default();
    let next: Vec<NodeKey> = cs
        .into_iter()
        .filter(|(n, cp)| !n.is_empty() && !(n == d && cp.as_str() == ps))
        .map(|(n, cp)| (n, cp.as_str().to_owned()))
        .collect();
    Ok((name, role, st, ifc, next))
}

async fn walk_tree(bus: &Connection, d: &str, root: &str) -> Result<Vec<Raw>> {
    let root_key = (d.to_owned(), root.to_owned());
    let (rname, rrole, rst, rifc, rnext) =
        fetch_node_meta(bus, d, root).await?;
    ensure!(!rst.contains(St::Defunct), "AT-SPI became defunct");
    let root_sel = vec![Segment {
        role: format!("{rrole:?}"),
        name: rname,
        index: None,
    }];
    let mut seen = HashSet::from([root_key.clone()]);
    let mut out =
        vec![(root_key.0, root_key.1, root_sel.clone(), rrole, rst, rifc)];
    // Each group is (parent_selector, child_keys) so sibling disambiguation is
    // exact per parent even when BFS batches across parents at the same depth.
    let mut groups: Vec<(Selector, Vec<NodeKey>)> = Vec::new();
    let first_kids: Vec<NodeKey> = rnext
        .into_iter()
        .filter(|c| seen.insert(c.clone()))
        .collect();
    if !first_kids.is_empty() {
        groups.push((root_sel, first_kids));
    }
    while !groups.is_empty() && out.len() < MAX_NODES {
        let mut flat_jobs = Vec::new();
        let mut group_lens = Vec::with_capacity(groups.len());
        let mut parent_sels = Vec::with_capacity(groups.len());
        for (psel, kids) in groups {
            if psel.len() >= MAX_DEPTH {
                continue;
            }
            group_lens.push(kids.len());
            parent_sels.push(psel);
            flat_jobs.extend(kids);
        }
        if flat_jobs.is_empty() {
            break;
        }
        let futs = flat_jobs.into_iter().map(|key| async move {
            let res = fetch_node_meta(bus, &key.0, &key.1).await;
            (key, res)
        });
        let mut results = futures::stream::iter(futs)
            .buffered(64)
            .collect::<Vec<_>>()
            .await
            .into_iter();
        let mut next_groups = Vec::new();
        for (psel, len) in parent_sels.into_iter().zip(group_lens) {
            let mut valid = Vec::new();
            let mut segs = Vec::new();
            for _ in 0..len {
                let Some((key, res)) = results.next() else {
                    break;
                };
                match res {
                    Ok((name, role, st, ifc, kids)) => {
                        if st.contains(St::Defunct) {
                            continue;
                        }
                        segs.push(Segment {
                            role: format!("{role:?}"),
                            name,
                            index: None,
                        });
                        valid.push((key, role, st, ifc, kids));
                    }
                    Err(e) if is_bus_dead(&e) && key.0 == d => return Err(e),
                    Err(_) => continue,
                }
            }
            disambiguate_siblings(&mut segs);
            for ((key, role, st, ifc, kids), seg) in valid.into_iter().zip(segs)
            {
                if out.len() >= MAX_NODES {
                    break;
                }
                let mut sel = psel.clone();
                sel.push(seg);
                if sel.len() < MAX_DEPTH {
                    let ckids: Vec<NodeKey> = kids
                        .into_iter()
                        .filter(|c| seen.insert(c.clone()))
                        .collect();
                    if !ckids.is_empty() {
                        next_groups.push((sel.clone(), ckids));
                    }
                }
                out.push((key.0, key.1, sel, role, st, ifc));
            }
        }
        groups = next_groups;
    }
    Ok(out)
}

async fn hydrate_one(
    bus: &Connection,
    cached_actions: Option<Vec<String>>,
    (d, p, selector, role, st, ifc): Raw,
) -> Result<(NodeKey, Role, InterfaceSet, Vec<String>, Node)> {
    let (ds, ps) = (d.as_str(), p.as_str());
    let ca = cached_actions.filter(|a| !a.is_empty());
    let show = st.contains(St::Visible) && st.contains(St::Showing);
    // Also fetch bounds for offscreen Visible interactive widgets so specs can
    // tell whether a target sits above or below the viewport and scroll to it.
    let need_b = ifc.contains(Ifc::Component)
        && (show || (st.contains(St::Visible) && is_interactive_role(role)));
    let need_v = show && ifc.contains(Ifc::Value);
    let (ci, ai, ti, vi) = (
        "org.a11y.atspi.Component",
        "org.a11y.atspi.Action",
        "org.a11y.atspi.Text",
        "org.a11y.atspi.Value",
    );
    let (b, a, txt, val) = tokio::try_join!(
        async {
            if !need_b {
                return Ok::<_, anyhow::Error>(None);
            }
            let arg = (CoordType::Window as u32,);
            match bus
                .call_method(Some(ds), ps, Some(ci), "GetExtents", &arg)
                .await
            {
                Ok(m) => Ok(m
                    .body()
                    .deserialize::<(i32, i32, i32, i32)>()
                    .ok()
                    .map(|(x, y, w, h)| [x, y, w, h])),
                Err(e) => {
                    let err = anyhow::Error::from(e);
                    if is_bus_dead(&err) {
                        Err(err)
                    } else {
                        Ok(None)
                    }
                }
            }
        },
        async {
            if let Some(a) = ca {
                return Ok::<_, anyhow::Error>(a);
            }
            if !ifc.contains(Ifc::Action) {
                return Ok(Vec::new());
            }
            match bus
                .call_method(Some(ds), ps, Some(ai), "GetActions", &())
                .await
            {
                Ok(m) => {
                    let r: Vec<(String, String, String)> =
                        m.body().deserialize().unwrap_or_default();
                    Ok(r.into_iter()
                        .take(MAX_ACTIONS)
                        .map(|(n, _, _)| n)
                        .collect())
                }
                Err(e) => {
                    let err = anyhow::Error::from(e);
                    if is_bus_dead(&err) {
                        Err(err)
                    } else {
                        Ok(Vec::new())
                    }
                }
            }
        },
        async {
            if !(show && ifc.contains(Ifc::Text) && role != Role::PasswordText)
            {
                return Ok::<_, anyhow::Error>(None);
            }
            match bus
                .call_method(
                    Some(ds),
                    ps,
                    Some(ti),
                    "GetText",
                    &(0i32, MAX_TEXT_CHARS as i32),
                )
                .await
            {
                Ok(m) => Ok(m.body().deserialize::<String>().ok().map(|t| {
                    if t.chars().count() > MAX_TEXT_CHARS {
                        t.chars().take(MAX_TEXT_CHARS).collect()
                    } else {
                        t
                    }
                })),
                Err(e) => {
                    let err = anyhow::Error::from(e);
                    if is_bus_dead(&err) {
                        Err(err)
                    } else {
                        Ok(None)
                    }
                }
            }
        },
        async {
            if !need_v {
                return Ok::<_, anyhow::Error>(None);
            }
            match bus
                .call_method(
                    Some(ds),
                    ps,
                    Some(PROPS),
                    "Get",
                    &(vi, "CurrentValue"),
                )
                .await
            {
                Ok(m) => Ok(m
                    .body()
                    .deserialize::<OwnedValue>()
                    .ok()
                    .and_then(|v| f64::try_from(v).ok())
                    .filter(|v| v.is_finite())),
                Err(e) => {
                    let err = anyhow::Error::from(e);
                    if is_bus_dead(&err) {
                        Err(err)
                    } else {
                        Ok(None)
                    }
                }
            }
        },
    )?;
    let checked = (st.contains(St::Checkable)
        || st.contains(St::Checked)
        || matches!(
            role,
            Role::CheckBox
                | Role::CheckMenuItem
                | Role::RadioButton
                | Role::RadioMenuItem
        ))
    .then(|| st.contains(St::Checked));
    let expanded = (st.contains(St::Expandable) || st.contains(St::Expanded))
        .then(|| st.contains(St::Expanded));
    let pressed = (st.contains(St::Pressed) || role == Role::ToggleButton)
        .then(|| st.contains(St::Pressed));
    let node = Node {
        selector,
        enabled: st.contains(St::Sensitive),
        showing: show,
        focused: st.contains(St::Focused),
        selected: st.contains(St::Selected),
        editable: !st.contains(St::ReadOnly)
            && (st.contains(St::Editable) || ifc.contains(Ifc::EditableText)),
        checked,
        expanded,
        pressed,
        actions: a.clone(),
        window_bounds: b,
        text: txt,
        value: val,
        active: st.contains(St::Active),
    };
    Ok(((d, p), role, ifc, a, node))
}

fn is_bus_dead(err: &anyhow::Error) -> bool {
    const K: &[&str] = &["ServiceUnknown", "NameHasNoOwner"];
    err.chain()
        .any(|c| K.iter().any(|k| c.to_string().contains(k)))
}

fn is_stale(err: &anyhow::Error) -> bool {
    const K: &[&str] = &[
        "UnknownMethod",
        "UnknownObject",
        "UnknownInterface",
        "ServiceUnknown",
        "NameHasNoOwner",
        "became defunct",
    ];
    err.chain()
        .any(|c| K.iter().any(|k| c.to_string().contains(k)))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn disambiguates_only_duplicate_siblings() {
        let mut segs = vec![
            Segment {
                role: "Button".into(),
                name: "Save".into(),
                index: None,
            },
            Segment {
                role: "Button".into(),
                name: "Delete".into(),
                index: None,
            },
            Segment {
                role: "Button".into(),
                name: "Delete".into(),
                index: None,
            },
        ];
        disambiguate_siblings(&mut segs);
        assert_eq!(segs[0].index, None);
        assert_eq!(segs[1].index, Some(0));
        assert_eq!(segs[2].index, Some(1));
    }

    #[test]
    fn assemble_bfs_prunes_defunct_descendants_and_limits() {
        let root = ("bus".to_owned(), "/root".to_owned());
        let ok_child = ("bus".to_owned(), "/ok".to_owned());
        let bad_child = ("bus".to_owned(), "/defunct".to_owned());
        let mut by_p = HashMap::new();
        by_p.insert(
            root.clone(),
            (
                "App".into(),
                Role::Application,
                StateSet::empty(),
                InterfaceSet::empty(),
            ),
        );
        by_p.insert(
            ok_child.clone(),
            (
                "Ok".into(),
                Role::Button,
                StateSet::empty(),
                InterfaceSet::empty(),
            ),
        );
        by_p.insert(
            bad_child.clone(),
            (
                "Gone".into(),
                Role::Button,
                StateSet::new(St::Defunct),
                InterfaceSet::empty(),
            ),
        );
        let mut kids = HashMap::new();
        kids.insert(root.clone(), vec![ok_child, bad_child]);
        let out = assemble_bfs(root, by_p, kids).unwrap();
        assert_eq!(out.len(), 2);
        assert_eq!(out[1].2.last().unwrap().name, "Ok");
    }
}

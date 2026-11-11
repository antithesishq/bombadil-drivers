use std::{
    collections::{HashMap, HashSet, VecDeque},
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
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
use tokio::{runtime::Runtime, sync::Notify, time::timeout};

use crate::model::{Node, Segment, Selector};

const IO_TO: Duration = Duration::from_secs(3);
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

#[derive(Default)]
struct Watch {
    dirty: AtomicBool,
    bounds_dirty: AtomicBool,
    notify: Notify,
}

struct A11yState {
    conn: A11yConn,
    app: Option<(u32, String, String, Instant)>,
    mode: CacheMode,
    force_walk: bool,
    stale_checks: u8,
    last_check: Instant,
    last_cache_len: usize,
    cache: HashMap<String, (Vec<String>, Option<[i32; 4]>)>,
    watch: Option<(Arc<Watch>, tokio::task::JoinHandle<()>)>,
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
    pub fn invalidate_bounds(&mut self) {
        self.st.cache.values_mut().for_each(|(_, b)| *b = None);
    }

    pub fn drain_events(&mut self) {
        if let Some((w, _)) = &self.st.watch {
            w.dirty.store(false, Ordering::Release);
        }
    }

    pub fn connect() -> Result<Self> {
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?;
        let force_walk =
            std::env::var_os("BOMBADIL_LINUX_NO_ATSPI_CACHE").is_some();
        let st = rt.block_on(async {
            let conn = timeout(IO_TO, A11yConn::new())
                .await
                .context("AT-SPI timeout")??;
            let watch = timeout(IO_TO, spawn_watcher())
                .await
                .ok()
                .and_then(Result::ok);
            Ok::<_, anyhow::Error>(A11yState {
                conn,
                app: None,
                mode: if force_walk {
                    CacheMode::Walk
                } else {
                    CacheMode::Unknown
                },
                force_walk,
                stale_checks: 0,
                last_check: Instant::now(),
                last_cache_len: 0,
                cache: HashMap::new(),
                watch,
            })
        })?;
        Ok(Self { rt, st })
    }

    pub fn wait_for_event(&self, max_wait: Duration) {
        let Some((w, _)) = &self.st.watch else {
            return std::thread::sleep(max_wait);
        };
        if w.dirty.swap(false, Ordering::AcqRel) {
            return;
        }
        self.rt.block_on(async {
            let n = w.notify.notified();
            if !w.dirty.swap(false, Ordering::AcqRel)
                && timeout(max_wait, n).await.is_ok()
            {
                tokio::time::sleep(Duration::from_micros(150)).await;
                w.dirty.store(false, Ordering::Release);
            }
        });
    }

    pub fn nodes(&mut self, pid: u32) -> Result<Vec<Node>> {
        self.rt
            .block_on(async { timeout(IO_TO, self.st.nodes(pid)).await })
            .context("AT-SPI timeout")?
    }
}

impl A11yState {
    async fn nodes(&mut self, pid: u32) -> Result<Vec<Node>> {
        for i in 0..3 {
            let res = self.nodes_once(pid).await;
            if i == 2 || !res.as_ref().err().is_some_and(is_stale) {
                return res;
            }
            self.app = None;
            self.cache.clear();
            tokio::time::sleep(Duration::from_millis(10)).await;
        }
        unreachable!()
    }

    async fn resolve_app(
        &mut self,
        pid: u32,
    ) -> Result<(String, String, Instant)> {
        if let Some((p, b, r, at)) = &self.app {
            if *p == pid {
                return Ok((b.clone(), r.clone(), *at));
            }
            self.mode = if self.force_walk {
                CacheMode::Walk
            } else {
                CacheMode::Unknown
            };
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
            if r.ok().and_then(|v| v.body().deserialize::<u32>().ok())
                == Some(pid)
            {
                roots.push((name, path.as_str().to_owned()));
            }
        }
        ensure!(roots.len() == 1, "expected 1 AT-SPI app for PID {pid}");
        let (name, root) = roots.remove(0);
        let at = Instant::now();
        self.cache.clear();
        self.stale_checks = 0;
        self.last_check = at;
        self.last_cache_len = 0;
        if self.mode == CacheMode::Unknown {
            // Chromium/Electron's Cache.GetItems freezes if queried before the
            // renderer finishes building its a11y tree; detect via ToolkitName.
            let tk = b
                .call_method(
                    Some(name.as_str()),
                    root.as_str(),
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
            if tk.contains("chrom") || tk.contains("electron") {
                self.mode = CacheMode::Walk;
            }
        }
        self.app = Some((pid, name.clone(), root.clone(), at));
        Ok((name, root, at))
    }

    async fn read_entries(
        &mut self,
        bn: &str,
        root: &str,
        attached_at: Instant,
    ) -> Result<Vec<Raw>> {
        let b = self.conn.connection();
        if self.mode == CacheMode::Walk {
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
                if is_stale(&err) {
                    return Err(err);
                }
                self.mode = CacheMode::Walk;
                return walk_tree(b, bn, root).await;
            }
        };
        let body = msg.body();
        let parsed = match self.mode {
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
                    self.mode = CacheMode::Modern;
                    build_modern(bn, root, items)
                } else if let Ok(items) =
                    body.deserialize::<Vec<LegacyCacheItem>>()
                {
                    self.mode = CacheMode::Legacy;
                    build_legacy(bn, root, items)
                } else {
                    Err(anyhow::anyhow!("unsupported AT-SPI cache format"))
                }
            }
            CacheMode::Walk => unreachable!(),
        };
        let entries = match parsed {
            Ok(e) => e,
            Err(e) if is_stale(&e) => return Err(e),
            Err(e) => {
                // Qt 6's legacy GetItems can return 0 items briefly after window
                // map; walk for now and retry the cache for 3s before giving up.
                if matches!(self.mode, CacheMode::Modern | CacheMode::Legacy)
                    && attached_at.elapsed() < Duration::from_secs(3)
                {
                    return walk_tree(b, bn, root).await;
                }
                eprintln!("[bombadil-linux] AT-SPI cache fallback ({e:#})");
                self.mode = CacheMode::Walk;
                return walk_tree(b, bn, root).await;
            }
        };
        // Repeatedly cross-check (3s, 6s, 9s, 12s) while cache size is static
        // and has no DocumentWeb, catching slow-loading Chromium/WebView caches
        // without penalizing GTK4 apps whose cache omits inert layout panels.
        let has_web = |es: &[Raw]| es.iter().any(|e| e.2 == Role::DocumentWeb);
        if self.stale_checks < 4
            && !has_web(&entries)
            && self.last_check.elapsed() >= Duration::from_secs(3)
        {
            self.last_check = Instant::now();
            if entries.len() == self.last_cache_len {
                self.stale_checks += 1;
                if let Ok(walked) = walk_tree(b, bn, root).await
                    && has_web(&walked)
                {
                    eprintln!(
                        "[bombadil-linux] AT-SPI cache missing DocumentWeb ({} vs {} nodes); using tree walk",
                        entries.len(),
                        walked.len()
                    );
                    self.mode = CacheMode::Walk;
                    return Ok(walked);
                }
            }
        }
        self.last_cache_len = entries.len();
        Ok(entries)
    }

    async fn nodes_once(&mut self, pid: u32) -> Result<Vec<Node>> {
        let (bn, root, at) = self.resolve_app(pid).await?;
        let entries = self.read_entries(&bn, &root, at).await?;
        let dirty = self
            .watch
            .as_ref()
            .is_none_or(|(w, _)| w.bounds_dirty.swap(false, Ordering::AcqRel));
        if dirty
            || entries.len() != self.cache.len()
            || !entries.iter().all(|e| self.cache.contains_key(&e.0))
        {
            self.cache.values_mut().for_each(|(_, b)| *b = None);
        }
        let b = self.conn.connection();
        let futs = entries
            .into_iter()
            .map(|e| hydrate_one(b, &bn, self.cache.get(&e.0).cloned(), e));
        let out: Vec<_> = futures::stream::iter(futs)
            .buffered(64)
            .collect::<Vec<_>>()
            .await
            .into_iter()
            .collect::<Result<_>>()?;
        self.cache = HashMap::with_capacity(out.len());
        Ok(out
            .into_iter()
            .map(|(p, a, b, n)| {
                self.cache.insert(p, (a, b));
                n
            })
            .collect())
    }
}

async fn spawn_watcher() -> Result<(Arc<Watch>, tokio::task::JoinHandle<()>)> {
    let ev = A11yConn::new().await?;
    let b = ev.connection().clone();
    let (rp, dp) = ("/org/a11y/atspi/registry", "/org/freedesktop/DBus");
    for (e, ifc) in [("object:", "Object"), ("window:", "Window")] {
        let _ = b
            .call_method(Some(REG), rp, Some(REG), "RegisterEvent", &(e,))
            .await;
        let r = format!("type='signal',interface='org.a11y.atspi.Event.{ifc}'");
        let _ = b
            .call_method(Some(DBUS), dp, Some(DBUS), "AddMatch", &(r,))
            .await;
    }
    let ws = Arc::new(Watch {
        bounds_dirty: AtomicBool::new(true),
        ..Watch::default()
    });
    let w = ws.clone();
    let task = tokio::spawn(async move {
        let (_keep, mut s) = (ev, MessageStream::from(&b));
        while let Some(Ok(msg)) = s.next().await {
            let h = msg.header();
            let ifc = h.interface().map(|i| i.as_str());
            let win = ifc == Some("org.a11y.atspi.Event.Window");
            if h.message_type() != MsgType::Signal
                || (!win && ifc != Some("org.a11y.atspi.Event.Object"))
            {
                continue;
            }
            let mem = h.member().map(|m| m.as_str());
            if win || matches!(mem, Some("BoundsChanged" | "ChildrenChanged")) {
                w.bounds_dirty.store(true, Ordering::Release);
            }
            w.dirty.store(true, Ordering::Release);
            w.notify.notify_waiters();
        }
    });
    Ok((ws, task))
}

type Raw = (String, Selector, Role, StateSet, InterfaceSet);
type Meta = (String, Role, StateSet, InterfaceSet);

fn assemble_bfs(
    root: &str,
    by_p: HashMap<String, Meta>,
    kids: HashMap<String, Vec<String>>,
) -> Result<Vec<Raw>> {
    ensure!(by_p.contains_key(root), "AT-SPI cache missing root {root}");
    let mut q = VecDeque::from([(root.to_owned(), Vec::new())]);
    let (mut seen, mut out) = (
        HashSet::with_capacity(by_p.len()),
        Vec::with_capacity(by_p.len()),
    );
    while let Some((p, mut sel)) = q.pop_front() {
        let Some((name, role, states, ifaces)) =
            seen.insert(p.clone()).then(|| by_p.get(&p)).flatten()
        else {
            continue;
        };
        ensure!(sel.len() < 64 && out.len() < 4096, "AT-SPI tree limit");
        ensure!(!states.contains(St::Defunct), "AT-SPI became defunct");
        sel.push(Segment {
            role: format!("{role:?}"),
            name: name.clone(),
        });
        if let Some(cs) = kids.get(&p) {
            q.extend(cs.iter().map(|c| (c.clone(), sel.clone())));
        }
        out.push((p, sel, *role, *states, *ifaces));
    }
    Ok(out)
}

fn build_modern(
    bus: &str,
    root: &str,
    items: Vec<CacheItem>,
) -> Result<Vec<Raw>> {
    let mut by_p = HashMap::with_capacity(items.len());
    let mut raw_k: HashMap<String, Vec<(i32, String)>> = HashMap::new();
    for it in items
        .into_iter()
        .filter(|i| i.object.name_as_str() == Some(bus))
    {
        let (p, par) =
            (it.object.path_as_str().to_owned(), it.parent.path_as_str());
        if it.parent.name_as_str() == Some(bus) && par != p {
            raw_k
                .entry(par.into())
                .or_default()
                .push((it.index, p.clone()));
        }
        by_p.insert(p, (it.short_name, it.role, it.states, it.ifaces));
    }
    let kids = raw_k
        .into_iter()
        .map(|(k, mut v)| {
            v.sort_by_key(|(i, _)| *i);
            (k, v.into_iter().map(|(_, c)| c).collect())
        })
        .collect();
    assemble_bfs(root, by_p, kids)
}

fn build_legacy(
    bus: &str,
    root: &str,
    items: Vec<LegacyCacheItem>,
) -> Result<Vec<Raw>> {
    let same = |n: Option<&str>| n.is_none_or(|s| s.is_empty() || s == bus);
    let mut by_p = HashMap::with_capacity(items.len());
    let mut kids: HashMap<String, Vec<String>> = HashMap::new();
    for it in items.into_iter().filter(|i| same(i.object.name_as_str())) {
        let (p, par) =
            (it.object.path_as_str().to_owned(), it.parent.path_as_str());
        let cs: Vec<String> = it
            .children
            .into_iter()
            .filter(|c| same(c.name_as_str()))
            .map(|c| c.path_as_str().to_owned())
            .filter(|c| c != &p)
            .collect();
        if !cs.is_empty() {
            kids.insert(p.clone(), cs);
        }
        if same(it.parent.name_as_str()) && par != p {
            let e = kids.entry(par.into()).or_default();
            if !e.contains(&p) {
                e.push(p.clone());
            }
        }
        by_p.insert(p, (it.short_name, it.role, it.states, it.ifaces));
    }
    if !by_p.contains_key(root) && kids.contains_key(root) {
        by_p.insert(
            root.to_owned(),
            (
                String::new(),
                Role::Application,
                StateSet::empty(),
                InterfaceSet::empty(),
            ),
        );
    }
    assemble_bfs(root, by_p, kids)
}

async fn walk_tree(bus: &Connection, d: &str, root: &str) -> Result<Vec<Raw>> {
    let mut seen = HashSet::from([root.to_owned()]);
    let mut level = vec![(root.to_owned(), Vec::<Segment>::new())];
    let mut out = Vec::new();
    while !level.is_empty() {
        let futs = level.into_iter().map(|(p, mut sel)| async move {
            let ps = p.as_str();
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
                    Ok::<_, anyhow::Error>(dbus!(
                        bus,
                        d,
                        ps,
                        ACC,
                        "GetRole",
                        &()
                    ))
                },
                async {
                    Ok::<_, anyhow::Error>(dbus!(
                        bus,
                        d,
                        ps,
                        ACC,
                        "GetState",
                        &()
                    ))
                },
                async {
                    Ok::<_, anyhow::Error>(dbus!(
                        bus,
                        d,
                        ps,
                        ACC,
                        "GetInterfaces",
                        &()
                    ))
                },
                async {
                    Ok::<_, anyhow::Error>(dbus!(
                        bus,
                        d,
                        ps,
                        ACC,
                        "GetChildren",
                        &()
                    ))
                },
            )?;
            ensure!(!st.contains(St::Defunct), "AT-SPI became defunct");
            let name = String::try_from(nv).unwrap_or_default();
            sel.push(Segment {
                role: format!("{role:?}"),
                name,
            });
            let next: Vec<String> = cs
                .into_iter()
                .filter(|(n, cp)| n == d && cp.as_str() != ps)
                .map(|(_, cp)| cp.as_str().to_owned())
                .collect();
            Ok::<_, anyhow::Error>(((p, sel, role, st, ifc), next))
        });
        let rows: Vec<_> = futures::stream::iter(futs)
            .buffered(64)
            .collect::<Vec<_>>()
            .await
            .into_iter()
            .collect::<Result<_>>()?;
        level = Vec::new();
        for (raw, next) in rows {
            ensure!(raw.1.len() < 64 && out.len() < 4096, "AT-SPI tree limit");
            for c in next {
                if seen.insert(c.clone()) {
                    level.push((c, raw.1.clone()));
                }
            }
            out.push(raw);
        }
    }
    Ok(out)
}

async fn hydrate_one(
    bus: &Connection,
    d: &str,
    cached: Option<(Vec<String>, Option<[i32; 4]>)>,
    (p, selector, role, st, ifc): Raw,
) -> Result<(String, Vec<String>, Option<[i32; 4]>, Node)> {
    let ps = p.as_str();
    let (ca, cb) =
        cached.map_or((None, None), |(a, b)| ((!a.is_empty()).then_some(a), b));
    let show = st.contains(St::Visible) && st.contains(St::Showing);
    let need_b = show && ifc.contains(Ifc::Component);
    let (ci, ai, ti) = (
        "org.a11y.atspi.Component",
        "org.a11y.atspi.Action",
        "org.a11y.atspi.Text",
    );
    let (b, a, txt) = tokio::try_join!(
        async {
            if !need_b || cb.is_some() {
                return Ok::<_, anyhow::Error>(need_b.then_some(cb).flatten());
            }
            let arg = (CoordType::Window as u32,);
            let (x, y, w, h): (i32, i32, i32, i32) =
                dbus!(bus, d, ps, ci, "GetExtents", &arg);
            Ok(Some([x, y, w, h]))
        },
        async {
            if let Some(a) = ca {
                return Ok::<_, anyhow::Error>(a);
            }
            if !ifc.contains(Ifc::Action) {
                return Ok(Vec::new());
            }
            let r: Vec<(String, String, String)> =
                dbus!(bus, d, ps, ai, "GetActions", &());
            ensure!(r.len() <= 64, "too many AT-SPI actions");
            Ok(r.into_iter().map(|(n, _, _)| n).collect())
        },
        async {
            if !(show && ifc.contains(Ifc::Text) && role != Role::PasswordText)
            {
                return Ok::<_, anyhow::Error>(None);
            }
            let t: String = dbus!(bus, d, ps, ti, "GetText", &(0i32, -1i32));
            ensure!(t.chars().count() <= 4096, "text > 4096 chars");
            Ok(Some(t))
        },
    )?;
    let node = Node {
        selector,
        enabled: st.contains(St::Sensitive),
        showing: show,
        focused: st.contains(St::Focused),
        selected: st.contains(St::Selected),
        editable: st.contains(St::Editable) && ifc.contains(Ifc::EditableText),
        actions: a.clone(),
        window_bounds: b,
        text: txt,
        active: st.contains(St::Active),
    };
    Ok((p, a, b, node))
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

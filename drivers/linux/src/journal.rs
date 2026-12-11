use std::{collections::BTreeMap, process::Stdio, time::Duration};

use anyhow::{Context, Result, ensure};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use tokio::{io::AsyncReadExt, process::Command, runtime::Runtime};

const MAX_ENTRIES: usize = 1000;
const MAX_BYTES: u64 = 4 * 1024 * 1024;

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub struct LogOptions {
    scope: Scope,
    level: Level,
    #[serde(default)]
    exact: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
struct Scope {
    system_unit: Option<String>,
    user_unit: Option<String>,
    identifier: Option<String>,
    kernel: Option<bool>,
    module: Option<Module>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
struct Module {
    field: String,
    value: String,
}

#[derive(Clone, Copy, Debug, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
enum Level {
    Emerg,
    Alert,
    Crit,
    Err,
    Warning,
    Notice,
    Info,
    Debug,
}

impl LogOptions {
    fn matches(&self) -> Result<Vec<String>> {
        let mut out = Vec::new();
        for (k, v) in [
            ("_SYSTEMD_UNIT", &self.scope.system_unit),
            ("_SYSTEMD_USER_UNIT", &self.scope.user_unit),
            ("SYSLOG_IDENTIFIER", &self.scope.identifier),
        ] {
            if let Some(v) = v {
                ensure!(!v.is_empty() && !v.contains('\0'), "invalid scope");
                out.push(format!("{k}={v}"));
            }
        }
        if let Some(k) = self.scope.kernel {
            ensure!(k, "kernel scope must be true");
            out.push("_TRANSPORT=kernel".into());
        }
        ensure!(!out.is_empty(), "journal scope required");
        if let Some(m) = &self.scope.module {
            let b = m.field.as_bytes();
            let ok = !b.is_empty()
                && !b[0].is_ascii_digit()
                && b.iter().all(|c| {
                    c.is_ascii_uppercase() || c.is_ascii_digit() || *c == b'_'
                });
            ensure!(
                ok && !m.value.is_empty() && !m.value.contains('\0'),
                "bad"
            );
            ensure!(
                !matches!(
                    m.field.as_str(),
                    "_SYSTEMD_UNIT"
                        | "_SYSTEMD_USER_UNIT"
                        | "SYSLOG_IDENTIFIER"
                        | "_TRANSPORT"
                        | "PRIORITY"
                ),
                "reserved field"
            );
            out.push(format!("{}={}", m.field, m.value));
        }
        Ok(out)
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LogEntry {
    pub cursor: String,
    pub timestamp_micros: String,
    pub priority: u8,
    pub message: Value,
    pub fields: BTreeMap<String, Value>,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct LogBatch {
    pub cursor: String,
    pub entries: Vec<LogEntry>,
}

pub struct Journal {
    rt: Runtime,
    queries: Vec<(LogOptions, Option<String>)>,
}

impl Journal {
    pub fn start(opts: Vec<LogOptions>) -> Result<Option<Self>> {
        if opts.is_empty() {
            return Ok(None);
        }
        opts.iter().try_for_each(|o| o.matches().map(|_| ()))?;
        let rt = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()?;
        let mut j = Self {
            rt,
            queries: Vec::with_capacity(opts.len()),
        };
        for o in opts {
            let rows = j.read(&o, &["--lines=1".into()])?;
            let cur = rows
                .last()
                .and_then(|r| r.get("__CURSOR").and_then(Value::as_str))
                .map(str::to_string);
            j.queries.push((o, cur));
        }
        Ok(Some(j))
    }

    fn read(
        &self,
        opt: &LogOptions,
        args: &[String],
    ) -> Result<Vec<BTreeMap<String, Value>>> {
        self.rt.block_on(async {
            tokio::time::timeout(Duration::from_secs(3), async {
                let mut cmd = Command::new("journalctl");
                cmd.args(["--boot", "--no-pager", "--output=json", "--all"]);
                if opt.scope.user_unit.is_some() {
                    cmd.arg("--user");
                }
                let mut ch = cmd
                    .args(args)
                    .env("LC_ALL", "C")
                    .stdin(Stdio::null())
                    .stdout(Stdio::piped())
                    .stderr(Stdio::piped())
                    .kill_on_drop(true)
                    .spawn()
                    .context("start journalctl")?;
                let (mut out, mut err) = (Vec::new(), Vec::new());
                let mut op = ch.stdout.take().unwrap().take(MAX_BYTES + 1);
                let mut ep = ch.stderr.take().unwrap().take(65537);
                tokio::try_join!(
                    op.read_to_end(&mut out),
                    ep.read_to_end(&mut err)
                )?;
                ensure!(
                    out.len() as u64 <= MAX_BYTES,
                    "journal collection overflow"
                );
                ensure!(err.len() <= 65536, "journal diagnostic overflow");
                let err_txt = String::from_utf8_lossy(&err);
                let real_err: Vec<&str> = err_txt
                    .lines()
                    .map(str::trim)
                    .filter(|l| !l.is_empty() && !l.starts_with("Hint:"))
                    .collect();
                ensure!(
                    ch.wait().await?.success() && real_err.is_empty(),
                    "journalctl incomplete access: {}",
                    real_err.join("; ")
                );
                out.split(|b| *b == b'\n')
                    .filter(|l| !l.is_empty())
                    .map(|l| {
                        serde_json::from_slice(l)
                            .context("invalid journal JSON")
                    })
                    .collect()
            })
            .await
            .context("journal timed out")?
        })
    }

    pub fn poll(&mut self) -> Result<Vec<LogBatch>> {
        let mut batches = Vec::with_capacity(self.queries.len());
        let mut next_cursors = Vec::with_capacity(self.queries.len());
        for (opt, cur) in &self.queries {
            let p = opt.level as u8;
            let lo = if opt.exact { p } else { 0 };
            let mut args = Vec::new();
            if let Some(cur) = cur {
                let anc = self.read(
                    opt,
                    &[format!("--cursor={cur}"), "--lines=+1".into()],
                )?;
                let head = anc
                    .first()
                    .and_then(|r| r.get("__CURSOR").and_then(Value::as_str));
                ensure!(head == Some(cur.as_str()), "journal cursor was lost");
                args.push(format!("--after-cursor={cur}"));
            }
            args.extend([
                format!("--lines=+{}", MAX_ENTRIES + 1),
                format!("--priority={lo}..{p}"),
                "--".into(),
            ]);
            args.extend(opt.matches()?);
            let rows = self.read(opt, &args)?;
            ensure!(rows.len() <= MAX_ENTRIES, "journal entry limit exceeded");
            let mut entries = Vec::with_capacity(rows.len());
            for fields in rows {
                let req = |k| {
                    fields
                        .get(k)
                        .and_then(Value::as_str)
                        .map(str::to_string)
                        .context(k)
                };
                let priority: u8 = req("PRIORITY")?.parse()?;
                ensure!(priority <= 7, "invalid priority");
                let message =
                    fields.get("MESSAGE").cloned().unwrap_or(Value::Null);
                entries.push(LogEntry {
                    cursor: req("__CURSOR")?,
                    timestamp_micros: req("__REALTIME_TIMESTAMP")?,
                    priority,
                    message,
                    fields,
                });
            }
            let next_cur = entries
                .last()
                .map(|e| e.cursor.clone())
                .or_else(|| cur.clone());
            let cursor = next_cur.clone().unwrap_or_default();
            next_cursors.push(next_cur);
            batches.push(LogBatch { cursor, entries });
        }
        for ((_, cur), next) in self.queries.iter_mut().zip(next_cursors) {
            *cur = next;
        }
        Ok(batches)
    }
}

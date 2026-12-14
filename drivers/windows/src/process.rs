//! Launching, tracking and terminating the target app's processes and
//! discovering its visible top-level windows.

use std::collections::HashSet;
use std::os::windows::io::{AsHandle, OwnedHandle};
use std::process::{Child, Command, Stdio};
use std::thread::sleep;
use std::time::{Duration, Instant};

use anyhow::{Context, Result};
use windows::Win32::Foundation::{CloseHandle, HWND, LPARAM, STILL_ACTIVE};
use windows::Win32::System::Diagnostics::ToolHelp::{
    CreateToolhelp32Snapshot, PROCESSENTRY32W, Process32FirstW, Process32NextW,
    TH32CS_SNAPPROCESS,
};
use windows::Win32::System::Threading::{
    GetExitCodeProcess, OpenProcess, PROCESS_QUERY_LIMITED_INFORMATION,
    PROCESS_TERMINATE, TerminateProcess,
};
use windows::Win32::UI::WindowsAndMessaging::{
    EnumChildWindows, EnumWindows, GetWindowThreadProcessId, IsWindowVisible,
};
use windows::core::BOOL;

/// How often to re-scan the full process table for new child processes.
const PROC_RESCAN_INTERVAL: Duration = Duration::from_millis(500);

pub(crate) struct ProcessTracker {
    child: Child,
    process_name: Option<String>,
    /// Cached PIDs belonging to the app so we don't call
    /// `CreateToolhelp32Snapshot` on every single read.
    tracked_pids: HashSet<u32>,
    /// Subset of `tracked_pids` matching `--process-name`.
    named_pids: HashSet<u32>,
    last_scan: Instant,
}

impl ProcessTracker {
    /// Stops any pre-existing `--process-name` processes and spawns `command`.
    /// Returns `(tracker, stop_existing_us, spawn_us)`.
    pub(crate) fn spawn(
        command: &[String],
        process_name: Option<String>,
    ) -> Result<(Self, u128, u128)> {
        // A fresh app each run, so runs replay from the same start.
        let stop_t = Instant::now();
        if let Some(name) = &process_name {
            stop_processes(&named_processes(name));
        }
        let stop_existing_us = stop_t.elapsed().as_micros();

        let spawn_t = Instant::now();
        let (program, arguments) =
            command.split_first().context("no command")?;
        // Never let the target app read from Bombadil's stdin or write to our
        // JSONL protocol stdout; forward its stdout to stderr instead.
        let child_stdout = std::io::stderr()
            .as_handle()
            .try_clone_to_owned()
            .map(|h: OwnedHandle| Stdio::from(h))
            .unwrap_or_else(|_| Stdio::null());
        let child = Command::new(program)
            .args(arguments)
            .stdin(Stdio::null())
            .stdout(child_stdout)
            .spawn()
            .with_context(|| format!("failed to start `{program}`"))?;
        let spawn_us = spawn_t.elapsed().as_micros();

        let named_pids = process_name
            .as_deref()
            .map(named_processes)
            .unwrap_or_default();
        let mut tracked_pids = HashSet::from([child.id()]);
        tracked_pids.extend(&named_pids);

        let tracker = Self {
            child,
            process_name,
            tracked_pids,
            named_pids,
            last_scan: Instant::now() - PROC_RESCAN_INTERVAL,
        };
        Ok((tracker, stop_existing_us, spawn_us))
    }

    pub(crate) fn child_exit_code(&mut self) -> Result<Option<i32>> {
        Ok(self.child.try_wait()?.and_then(|s| s.code()))
    }

    /// Refreshes tracked PIDs using a single `CreateToolhelp32Snapshot` when
    /// needed, or verifies cached PIDs in microseconds via
    /// `GetExitCodeProcess`. Returns `(processes, named_alive)`.
    pub(crate) fn refresh(&mut self, force_scan: bool) -> (HashSet<u32>, bool) {
        let mut any_exited = false;
        if !force_scan {
            let before = self.tracked_pids.len();
            self.tracked_pids.retain(|&pid| is_process_alive(pid));
            self.named_pids
                .retain(|pid| self.tracked_pids.contains(pid));
            any_exited = self.tracked_pids.len() != before;
        }
        let need_scan = force_scan
            || any_exited
            || self.tracked_pids.is_empty()
            || self.last_scan.elapsed() >= PROC_RESCAN_INTERVAL;

        if !need_scan {
            return (self.tracked_pids.clone(), !self.named_pids.is_empty());
        }

        let all = process_list();
        let child_id = self.child.id();
        let mut ours = if is_process_alive(child_id) {
            HashSet::from([child_id])
        } else {
            HashSet::new()
        };
        let mut seeds = HashSet::from([child_id]);
        loop {
            let before = seeds.len();
            for &(pid, parent, _) in &all {
                if seeds.contains(&parent) {
                    seeds.insert(pid);
                    ours.insert(pid);
                }
            }
            if seeds.len() == before {
                break;
            }
        }
        let mut named = HashSet::new();
        if let Some(name) = &self.process_name {
            for (pid, _, exe) in &all {
                if exe.eq_ignore_ascii_case(name) {
                    ours.insert(*pid);
                    named.insert(*pid);
                }
            }
        }
        let named_alive = !named.is_empty();
        self.tracked_pids = ours.clone();
        self.named_pids = named;
        self.last_scan = Instant::now();
        (ours, named_alive)
    }

    pub(crate) fn stop_all(&mut self) {
        let (processes, _) = self.refresh(true);
        let _ = self.child.kill();
        stop_processes(&processes);
    }
}

/// Visible top-level windows that belong to the app, in z-order. A packaged
/// app's window belongs to ApplicationFrameHost and holds the app's own
/// window as a child, so those count as well.
pub(crate) fn app_windows(processes: &HashSet<u32>) -> Vec<HWND> {
    unsafe extern "system" fn collect(hwnd: HWND, list: LPARAM) -> BOOL {
        unsafe { (*(list.0 as *mut Vec<HWND>)).push(hwnd) };
        true.into()
    }
    let mut top = Vec::<HWND>::new();
    unsafe {
        let _ = EnumWindows(Some(collect), LPARAM(&mut top as *mut _ as isize));
    }
    top.into_iter()
        .filter(|&hwnd| unsafe { IsWindowVisible(hwnd) }.as_bool())
        .filter(|&hwnd| {
            if processes.contains(&window_process(hwnd)) {
                return true;
            }
            let mut children = Vec::<HWND>::new();
            unsafe {
                let _ = EnumChildWindows(
                    Some(hwnd),
                    Some(collect),
                    LPARAM(&mut children as *mut _ as isize),
                );
            }
            children
                .into_iter()
                .any(|child| processes.contains(&window_process(child)))
        })
        .collect()
}

fn window_process(hwnd: HWND) -> u32 {
    let mut pid = 0;
    unsafe { GetWindowThreadProcessId(hwnd, Some(&mut pid)) };
    pid
}

fn is_process_alive(pid: u32) -> bool {
    unsafe {
        let Ok(handle) =
            OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, false, pid)
        else {
            return false;
        };
        let mut code = 0u32;
        let alive = GetExitCodeProcess(handle, &mut code).is_ok()
            && code == STILL_ACTIVE.0 as u32;
        let _ = CloseHandle(handle);
        alive
    }
}

/// Every process: (pid, parent pid, executable name).
fn process_list() -> Vec<(u32, u32, String)> {
    let mut processes = Vec::new();
    unsafe {
        let Ok(snapshot) = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0)
        else {
            return processes;
        };
        let mut entry = PROCESSENTRY32W {
            dwSize: size_of::<PROCESSENTRY32W>() as u32,
            ..Default::default()
        };
        let mut more = Process32FirstW(snapshot, &mut entry).is_ok();
        while more {
            let len = entry
                .szExeFile
                .iter()
                .position(|&c| c == 0)
                .unwrap_or(entry.szExeFile.len());
            processes.push((
                entry.th32ProcessID,
                entry.th32ParentProcessID,
                String::from_utf16_lossy(&entry.szExeFile[..len]),
            ));
            more = Process32NextW(snapshot, &mut entry).is_ok();
        }
        let _ = CloseHandle(snapshot);
    }
    processes
}

fn named_processes(name: &str) -> HashSet<u32> {
    process_list()
        .into_iter()
        .filter(|(_, _, exe)| exe.eq_ignore_ascii_case(name))
        .map(|(pid, ..)| pid)
        .collect()
}

fn stop_processes(pids: &HashSet<u32>) {
    for &pid in pids {
        unsafe {
            if let Ok(process) = OpenProcess(PROCESS_TERMINATE, false, pid) {
                let _ = TerminateProcess(process, 1);
                let _ = CloseHandle(process);
            }
        }
    }
    // Let their windows go before the next session looks for windows.
    let deadline = Instant::now() + Duration::from_secs(5);
    while Instant::now() < deadline
        && pids.iter().any(|&pid| is_process_alive(pid))
    {
        sleep(Duration::from_millis(10));
    }
}

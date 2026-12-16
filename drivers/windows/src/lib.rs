//! A black-box Bombadil driver for Windows desktop apps. It reads UI
//! Automation trees and sends real mouse and keyboard input, so the app
//! needs no instrumentation.

#[cfg(windows)]
mod input;
pub mod model;
#[cfg(windows)]
pub mod platform;
#[cfg(windows)]
mod process;
pub mod protocol;
#[cfg(windows)]
mod regions;
#[cfg(windows)]
pub mod screenshot;
#[cfg(windows)]
mod uia;

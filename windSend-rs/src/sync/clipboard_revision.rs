//! Native change identities are local to one watcher lifetime. Equal contents
//! alone cannot distinguish a repeated notification from another application's copy.

#[derive(Default)]
pub(super) struct ClipboardRevisions {
    #[cfg(target_os = "linux")]
    selection: Option<x11::Selection>,
}

impl ClipboardRevisions {
    pub fn start() -> Self {
        #[cfg(target_os = "linux")]
        if std::env::var_os("WAYLAND_DISPLAY").is_none() {
            match x11::Selection::subscribe() {
                Ok(selection) => {
                    return Self {
                        selection: Some(selection),
                    };
                }
                Err(error) => {
                    tracing::debug!(%error, "clipboard revision unavailable, using content changes")
                }
            }
        }
        Self::default()
    }

    pub fn current(&mut self) -> Option<u64> {
        #[cfg(target_os = "windows")]
        return clipboard_win::seq_num().map(|value| u64::from(value.get()));

        #[cfg(target_os = "macos")]
        return Some(objc2_app_kit::NSPasteboard::generalPasteboard().changeCount() as u64);

        #[cfg(target_os = "linux")]
        match self.selection.as_mut()?.revision() {
            Ok(value) => Some(value),
            Err(error) => {
                self.selection = None;
                tracing::warn!(%error, "lost X11 clipboard revisions, using content changes");
                None
            }
        }

        #[cfg(not(any(target_os = "linux", target_os = "windows", target_os = "macos")))]
        None
    }
}

#[cfg(target_os = "linux")]
mod x11 {
    use x11rb::{
        connection::Connection,
        protocol::{
            Event,
            xfixes::{self, SelectionEventMask},
            xproto::{Atom, ConnectionExt},
        },
        rust_connection::RustConnection,
    };

    pub(super) struct Selection {
        connection: RustConnection,
        clipboard: Atom,
        generation: u64,
    }

    impl Selection {
        pub fn subscribe() -> anyhow::Result<Self> {
            let (connection, screen) = x11rb::connect(None)?;
            let root = connection.setup().roots[screen].root;
            let clipboard = connection.intern_atom(false, b"CLIPBOARD")?.reply()?.atom;
            xfixes::query_version(&connection, 5, 0)?.reply()?;
            xfixes::select_selection_input(
                &connection,
                root,
                clipboard,
                SelectionEventMask::SET_SELECTION_OWNER,
            )?
            .check()?;
            Ok(Self {
                connection,
                clipboard,
                generation: 0,
            })
        }

        pub fn revision(&mut self) -> anyhow::Result<u64> {
            // A window can claim the selection repeatedly. Fence the XFixes queue
            // after a write and count claims, even when the owner ID is reused.
            // Only the existing watcher and writes sample this connection.
            self.connection
                .get_selection_owner(self.clipboard)?
                .reply()?;
            while let Some(event) = self.connection.poll_for_event()? {
                if matches!(event, Event::XfixesSelectionNotify(_)) {
                    self.generation = self.generation.wrapping_add(1);
                }
            }
            Ok(self.generation)
        }
    }
}

use std::{
    collections::HashMap,
    sync::{Arc, LazyLock, Mutex},
};

use tokio::sync::mpsc;
use tracing::trace;

use crate::sync::{
    clipboard_domain::{
        ClipboardApplyResult, ClipboardFingerprint, ClipboardObservationSource, ClipboardPayload,
        ClipboardSnapshot,
    },
    clipboard_revision::ClipboardRevisions,
    clipboard_watcher::{ClipboardWatcherHandle, start_clipboard_watcher},
};

pub static GLOBAL_CLIPBOARD_EVENT_HUB: LazyLock<ClipboardEventHubHandle> =
    LazyLock::new(ClipboardEventHubHandle::new);

#[derive(Clone, Default)]
pub struct ClipboardEventHubHandle {
    inner: Arc<Mutex<ClipboardEventHub>>,
    // A watcher must not see a successful write before its baseline is committed.
    // Session registration does not need to wait on clipboard I/O.
    clipboard: Arc<Mutex<ClipboardState>>,
}

#[derive(Default)]
struct ClipboardEventHub {
    session_sinks: HashMap<String, mpsc::UnboundedSender<ClipboardSnapshot>>,
    watcher: Option<ClipboardWatcherHandle>,
}

#[derive(Default)]
struct ClipboardState {
    revisions: Option<ClipboardRevisions>,
    baseline: Option<ObservedClipboard>,
}

struct ObservedClipboard {
    revision: Option<u64>,
    fingerprint: ClipboardFingerprint,
}

impl ObservedClipboard {
    fn new(payload: &ClipboardPayload, revision: Option<u64>) -> Self {
        Self {
            revision,
            fingerprint: payload.fingerprint(),
        }
    }

    fn capture(
        baseline: &mut Option<Self>,
        mut revision: impl FnMut() -> Option<u64>,
        read: impl FnOnce() -> Option<ClipboardSnapshot>,
    ) -> Option<ClipboardSnapshot> {
        let before = revision();
        if before.is_some()
            && baseline
                .as_ref()
                .is_some_and(|last| last.revision == before)
        {
            trace!(revision = ?before, "skipped known clipboard revision");
            return None;
        }

        let snapshot = read()?;
        let after = revision();
        if matches!((before, after), (Some(a), Some(b)) if a != b) {
            // The newer notification owns the next read. Never label stale
            // content with a newer revision and swallow its callback.
            trace!(?before, ?after, "clipboard changed during capture");
            return None;
        }

        let current = Self::new(&snapshot.payload, after);
        // Keep only the current state. On backends without a revision, A -> B -> A
        // must still deliver both external changes, however close they are.
        let duplicate = baseline.as_ref().is_some_and(|last| {
            (last.revision.is_none() || after.is_none())
                && last.fingerprint.semantically_matches(&current.fingerprint)
        });
        *baseline = Some(current);
        if duplicate {
            trace!("skipped unchanged clipboard content without a native revision");
            return None;
        }
        trace!(revision = ?after, "forwarding external clipboard change");
        Some(snapshot)
    }
}

impl ClipboardEventHubHandle {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn attach_session(&self, session_id: String) -> mpsc::UnboundedReceiver<ClipboardSnapshot> {
        let (sender, receiver) = mpsc::unbounded_channel();
        let should_start_watcher = {
            let mut hub = self.inner.lock().unwrap();
            let was_empty = hub.session_sinks.is_empty();
            hub.session_sinks.insert(session_id, sender);
            was_empty
        };

        if should_start_watcher && !cfg!(test) {
            self.start_watcher();
        }
        receiver
    }

    pub fn detach_session(&self, session_id: &str) {
        let watcher_to_stop = {
            let mut hub = self.inner.lock().unwrap();
            hub.session_sinks.remove(session_id);
            if !hub.session_sinks.is_empty() {
                return;
            }
            hub.watcher.take()
        };

        if let Some(watcher) = watcher_to_stop {
            watcher.stop();
        }
        *self.clipboard.lock().unwrap() = ClipboardState::default();
    }

    pub fn apply_remote(&self, payload: &ClipboardPayload) -> ClipboardApplyResult {
        self.apply_with(payload, || crate::config::CLIPBOARD.apply_payload(payload))
    }

    fn apply_with(
        &self,
        payload: &ClipboardPayload,
        apply: impl FnOnce() -> ClipboardApplyResult,
    ) -> ClipboardApplyResult {
        let mut clipboard = self.clipboard.lock().unwrap();
        let result = apply();
        if result.is_success() {
            let revision = clipboard
                .revisions
                .as_mut()
                .and_then(ClipboardRevisions::current);
            clipboard.baseline = Some(ObservedClipboard::new(payload, revision));
            trace!(?revision, "committed remote clipboard baseline");
        }
        result
    }

    fn start_watcher(&self) {
        {
            let mut clipboard = self.clipboard.lock().unwrap();
            let mut revisions = ClipboardRevisions::start();
            let before = revisions.current();
            clipboard.baseline = crate::config::CLIPBOARD
                .read_supported_snapshot(ClipboardObservationSource::OnDemandRead)
                .ok()
                .map(|snapshot| ObservedClipboard::new(&snapshot.payload, before));
            clipboard.revisions = Some(revisions);
        }
        let watcher = start_clipboard_watcher(self.clone());
        let mut hub = self.inner.lock().unwrap();
        if hub.watcher.is_none() && !hub.session_sinks.is_empty() {
            hub.watcher = Some(watcher);
        } else {
            drop(hub);
            watcher.stop();
        }
    }

    pub(super) fn clipboard_changed(&self) {
        self.observe_with(|| {
            crate::config::CLIPBOARD
                .read_supported_snapshot(ClipboardObservationSource::ClipboardWatcher)
                .map_err(|error| trace!(?error, "skipped unsupported clipboard state"))
                .ok()
        });
    }

    #[cfg(test)]
    pub fn observe_snapshot(&self, snapshot: ClipboardSnapshot) {
        self.observe_with(|| Some(snapshot));
    }

    fn observe_with(&self, read: impl FnOnce() -> Option<ClipboardSnapshot>) {
        let captured = {
            let mut clipboard = self.clipboard.lock().unwrap();
            let ClipboardState {
                revisions,
                baseline,
            } = &mut *clipboard;
            ObservedClipboard::capture(baseline, || revisions.as_mut()?.current(), read)
        };
        let Some(snapshot) = captured else { return };

        let senders = {
            let mut hub = self.inner.lock().unwrap();
            hub.session_sinks.retain(|_, sender| !sender.is_closed());
            hub.session_sinks.values().cloned().collect::<Vec<_>>()
        };
        for sender in senders {
            let _ = sender.send(snapshot.clone());
        }
    }
}

#[cfg(test)]
mod tests;

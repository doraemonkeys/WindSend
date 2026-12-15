use super::*;
use crate::sync::clipboard_domain::{
    ClipboardApplyDegradation, ClipboardApplyFailure, ImagePng, TextBundle,
};

fn text(value: &str) -> ClipboardSnapshot {
    ClipboardSnapshot::new(
        ClipboardPayload::Text(TextBundle::from_plain_text(value)),
        ClipboardObservationSource::ClipboardWatcher,
    )
}

#[test]
fn delayed_and_repeated_notifications_of_a_committed_revision_do_not_read_the_body() {
    let snapshot = text("remote");
    let mut baseline = Some(ObservedClipboard::new(&snapshot.payload, Some(17)));
    // No clock is consulted. Even a watcher first scheduled after the old
    // suppression deadline still sees the revision committed by the writer.
    for _ in 0..2 {
        let capture =
            ObservedClipboard::capture(&mut baseline, || Some(17), || panic!("read own write"));
        assert!(capture.is_none());
    }
}

#[test]
fn external_recopy_of_identical_content_is_forwarded_once_per_new_revision() {
    let snapshot = text("same");
    let mut baseline = Some(ObservedClipboard::new(&snapshot.payload, Some(1)));
    for revision in [2, 3] {
        let result =
            ObservedClipboard::capture(&mut baseline, || Some(revision), || Some(snapshot.clone()));
        assert_eq!(result.as_ref(), Some(&snapshot));
        assert!(
            ObservedClipboard::capture(&mut baseline, || Some(revision), || panic!()).is_none()
        );
    }
}

#[test]
fn an_unstable_or_failed_read_does_not_consume_the_new_revision() {
    let mut baseline = None;
    let mut revisions = [4, 5].into_iter();
    assert!(
        ObservedClipboard::capture(&mut baseline, || revisions.next(), || Some(text("old")))
            .is_none()
    );
    assert!(ObservedClipboard::capture(&mut baseline, || Some(5), || None).is_none());
    let current =
        ObservedClipboard::capture(&mut baseline, || Some(5), || Some(text("new"))).unwrap();
    assert_eq!(current.payload, text("new").payload);
}

#[test]
fn losing_revision_metadata_preserves_the_content_baseline() {
    let payload = text("a\r\nb").payload;
    let mut baseline = Some(ObservedClipboard::new(&payload, Some(3)));
    assert!(ObservedClipboard::capture(&mut baseline, || None, || Some(text("a\nb"))).is_none());
    assert!(ObservedClipboard::capture(&mut baseline, || None, || Some(text("changed"))).is_some());
}

#[test]
fn coalesced_writes_suppress_only_the_latest_state_across_all_sessions() {
    let hub = ClipboardEventHubHandle::new();
    let mut a = hub.attach_session("a".into());
    let mut b = hub.attach_session("b".into());
    for value in ["first", "second"] {
        hub.apply_with(&text(value).payload, || ClipboardApplyResult::Applied);
    }
    hub.observe_snapshot(text("second"));
    hub.observe_snapshot(text("second"));
    assert!(a.try_recv().is_err() && b.try_recv().is_err());

    // A local user can restore the previous text immediately.
    for value in ["first", "second"] {
        hub.observe_snapshot(text(value));
        hub.observe_snapshot(text(value));
        for receiver in [&mut a, &mut b] {
            assert_eq!(receiver.try_recv().unwrap().payload, text(value).payload);
            assert!(receiver.try_recv().is_err());
        }
    }
}

#[test]
fn failed_apply_does_not_mark_or_replace_the_previous_clip() {
    let hub = ClipboardEventHubHandle::new();
    let mut rx = hub.attach_session("a".into());
    hub.apply_with(&text("old").payload, || ClipboardApplyResult::Applied);
    let requested = text("failed").payload;
    hub.apply_with(&requested, || {
        ClipboardApplyResult::Failed(ClipboardApplyFailure::new(requested.kind(), "busy"))
    });
    hub.observe_snapshot(text("old"));
    assert!(rx.try_recv().is_err());
    hub.observe_snapshot(text("failed"));
    assert_eq!(rx.try_recv().unwrap().payload, requested);
}

#[test]
fn plain_text_fallback_and_image_applies_establish_a_baseline_without_metadata() {
    let hub = ClipboardEventHubHandle::new();
    let mut rx = hub.attach_session("a".into());
    let rich = ClipboardPayload::Text(TextBundle::new("plain", Some("<b>plain</b>".into())));
    hub.apply_with(&rich, || {
        ClipboardApplyResult::AppliedWithDegradation(
            ClipboardApplyDegradation::HtmlDroppedPlainTextOnly,
        )
    });
    hub.observe_snapshot(text("plain"));
    let image = ClipboardPayload::ImagePng(ImagePng::new(
        include_bytes!("../../../icon-192.png").to_vec(),
    ));
    hub.apply_with(&image, || ClipboardApplyResult::Applied);
    hub.observe_snapshot(ClipboardSnapshot::new(
        image,
        ClipboardObservationSource::ClipboardWatcher,
    ));
    assert!(rx.try_recv().is_err());
    hub.observe_snapshot(text("plain"));
    assert_eq!(rx.try_recv().unwrap().payload, text("plain").payload);
}

#[test]
fn detach_keeps_the_baseline_until_the_last_subscription_ends() {
    let hub = ClipboardEventHubHandle::new();
    let _a = hub.attach_session("a".into());
    let mut b = hub.attach_session("b".into());
    hub.apply_with(&text("remote").payload, || ClipboardApplyResult::Applied);
    hub.detach_session("a");
    hub.observe_snapshot(text("remote"));
    assert!(b.try_recv().is_err());
    hub.detach_session("b");
    assert!(hub.clipboard.lock().unwrap().baseline.is_none());
}

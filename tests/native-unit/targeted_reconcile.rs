use super::ReconcileRequest;

#[test]
fn overlapping_requests_keep_their_own_receipts() {
    let commands = [
        "reconcile-app:a:com.test",
        "reconcile-running:b",
        "reconcile-app:c:com.test",
    ];
    let mut queue = super::RECONCILE_REQUEST
        .get_or_init(Default::default)
        .lock()
        .unwrap();
    for command in commands {
        queue.push_back(ReconcileRequest::parse(command).unwrap());
    }
    drop(queue);
    for command in commands {
        assert_eq!(
            super::take_reconcile_request(),
            ReconcileRequest::parse(command)
        );
    }
    assert!(super::take_reconcile_request().is_none());
}

#[test]
fn targeted_reconcile_keeps_package_list_and_request_id() {
    assert_eq!(
        ReconcileRequest::parse("reconcile-app:req-1:com.example.app,me.fakerqu.test"),
        Some(ReconcileRequest {
            id: "req-1".into(),
            packages: Some(vec!["com.example.app".into(), "me.fakerqu.test".into()])
        })
    );
}

#[test]
fn malformed_targeted_reconcile_is_rejected() {
    for request in [
        "reconcile-app::com.example.app",
        "reconcile-app:req:",
        "reconcile-app:req:../bad",
        "reconcile-app:req:a,,b",
    ] {
        assert_eq!(ReconcileRequest::parse(request), None, "{request}");
    }
}

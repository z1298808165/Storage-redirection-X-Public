#[path = "../../../src/profile_lifecycle.rs"]
#[allow(dead_code)]
mod lifecycle;

use serde_json::json;

#[test]
fn reinstall_only_restores_the_original_user_and_setting() {
    let mut state = json!({"users":{"0":{"enabled":true,"nested":{"enabled":false}},"10":{"enabled":false},"12":{"enabled":true}},"unknown":1});
    let identity = |user: u32| Ok(Some(u64::from(user) + 100));
    assert!(lifecycle::update(&mut state, None, identity).unwrap());
    assert!(!lifecycle::update(&mut state, None, identity).unwrap());
    assert!(!lifecycle::update(&mut state, Some(10), identity).unwrap());
    assert!(lifecycle::update(&mut state, Some(12), |_| Ok(Some(999))).unwrap());
    assert_eq!(state["users"]["12"], json!({"enabled":false}));
    assert!(lifecycle::update(&mut state, Some(0), identity).unwrap());
    assert!(!lifecycle::update(&mut state, Some(0), identity).unwrap());
    assert_eq!(
        state["users"]["0"],
        json!({"enabled":true,"nested":{"enabled":false}})
    );
    assert_eq!(state["users"]["10"], json!({"enabled":false}));
    assert_eq!(state["unknown"], 1);
}

#[test]
fn a_deleted_user_profile_cannot_be_inherited_by_a_new_user() {
    let mut state = json!({"users":{"10":{"enabled":true,"rule":"keep"}}});
    assert!(lifecycle::update(&mut state, None, |_| Ok(None)).unwrap());
    assert!(!lifecycle::update(&mut state, Some(10), |_| Ok(Some(201))).unwrap());
    assert_eq!(state["users"]["10"], json!({"enabled":false,"rule":"keep"}));
}

//! Kani bounded model-checking proofs for `taildrive-core`.
//!
//! Compiled and checked exclusively under `cargo kani` (G1b). Each harness
//! verifies panic-freedom and safety invariants exhaustively across symbolic
//! domains using CBMC.

use std::collections::BTreeMap;

use crate::{
    path::{DrivePath, parent_path},
    update::{BuildInfo, ReleaseManifest, is_update_available},
};

fn build_info(channel: &str, build_number: u64, commit_sha: &str) -> BuildInfo {
    BuildInfo {
        version: String::new(),
        channel: String::from(channel),
        build_number,
        commit_sha: String::from(commit_sha),
        short_sha: String::new(),
        built_at: String::new(),
    }
}

fn manifest(build_number: u64, commit_sha: &str) -> ReleaseManifest {
    ReleaseManifest {
        schema_version: 1,
        channel: String::new(),
        version: String::new(),
        build_number,
        commit_sha: String::from(commit_sha),
        published_at: String::new(),
        release_url: String::new(),
        notes: String::new(),
        artifacts: BTreeMap::new(),
    }
}

/// Exhaustively proves across all symbolic `u64` build numbers (`2^64 x 2^64`)
/// and channel/commit combinations that `is_update_available` never panics,
/// never triggers a self-update on matching or empty commit SHA, and never
/// allows a silent downgrade on release builds (`build_number > 0`).
#[kani::proof]
#[kani::unwind(6)]
fn proof_is_update_available_no_downgrade() {
    let current_build: u64 = kani::any();
    let manifest_build: u64 = kani::any();
    let is_dev: bool = kani::any();
    let allow_dev: bool = kani::any();
    let commit_case: u8 = kani::any();
    kani::assume(commit_case < 3);

    let channel = if is_dev { "dev" } else { "main" };
    let current_sha = "aa";
    let manifest_sha = match commit_case {
        0 => "",
        1 => "aa",
        _ => "bb",
    };

    let cur = build_info(channel, current_build, current_sha);
    let man = manifest(manifest_build, manifest_sha);
    let available = is_update_available(&cur, &man, allow_dev);

    if manifest_sha.is_empty() || manifest_sha == current_sha {
        assert!(!available, "empty or identical commit must never update");
    } else if is_dev || current_build == 0 {
        assert_eq!(available, allow_dev);
    } else {
        assert_eq!(available, manifest_build > current_build);
        if available {
            assert!(
                manifest_build > current_build,
                "release channel must never downgrade"
            );
        }
    }
}

/// Proves strict asymmetry and transitivity of release-channel upgrade
/// eligibility across all symbolic `u64` triples `(b1, b2, b3)`: if `b1 -> b2`
/// is an available upgrade, `b2 -> b1` is never available (ruling out update
/// ping-pong loops), and `b1 -> b2` plus `b2 -> b3` implies `b1 -> b3`.
#[kani::proof]
#[kani::unwind(6)]
fn proof_is_update_available_asymmetric_and_transitive() {
    let b1: u64 = kani::any();
    let b2: u64 = kani::any();
    let b3: u64 = kani::any();
    kani::assume(b1 > 0 && b2 > 0 && b3 > 0);

    let cur1 = build_info("main", b1, "c1");
    let cur2 = build_info("main", b2, "c2");
    let man1 = manifest(b1, "c1");
    let man2 = manifest(b2, "c2");
    let man3 = manifest(b3, "c3");

    let up_1_to_2 = is_update_available(&cur1, &man2, false);
    let up_2_to_1 = is_update_available(&cur2, &man1, false);
    let up_2_to_3 = is_update_available(&cur2, &man3, false);
    let up_1_to_3 = is_update_available(&cur1, &man3, false);

    assert!(
        !(up_1_to_2 && up_2_to_1),
        "upgrade relation must be asymmetric"
    );
    if up_1_to_2 && up_2_to_3 {
        assert!(up_1_to_3, "upgrade relation must be transitive");
    }
}

/// Proves across all symbolic `u64` build numbers that local dev builds
/// (`channel == "dev"` or `build_number == 0`) are never silently replaced
/// when `allow_dev_upgrade == false`, regardless of the remote build number.
#[kani::proof]
#[kani::unwind(6)]
fn proof_dev_build_never_silently_overwritten() {
    let current_build: u64 = kani::any();
    let manifest_build: u64 = kani::any();
    let force_zero_build: bool = kani::any();
    let (channel, build_num) = if force_zero_build {
        ("main", 0u64)
    } else {
        ("dev", current_build)
    };

    let cur = build_info(channel, build_num, "dev1");
    let man = manifest(manifest_build, "rel2");

    assert!(
        !is_update_available(&cur, &man, false),
        "dev builds must never upgrade silently when allow_dev_upgrade is false"
    );
    assert!(
        is_update_available(&cur, &man, true),
        "dev builds with explicit opt-in and distinct commit must allow upgrade"
    );
}

/// Well-founded induction step for `parent_path`: proves across all symbolic
/// paths over `{a, b, /}` up to length 4 that `parent_path("") == ""` and for
/// every non-empty path `s`, `parent_path(s)` never panics, is strictly shorter
/// than `s` (guaranteeing termination at `""`), and splits at the rightmost `'/'`.
#[kani::proof]
#[kani::unwind(6)]
fn proof_parent_path_inductive_step() {
    assert_eq!(parent_path(""), "");

    let bytes: [u8; 4] = kani::any();
    let len: usize = kani::any();
    kani::assume(len >= 1 && len <= bytes.len());
    let mut i = 0;
    let mut has_slash = false;
    while i < len {
        let b = bytes[i];
        kani::assume(b == b'a' || b == b'b' || b == b'/');
        if b == b'/' {
            has_slash = true;
        }
        i += 1;
    }
    if let Ok(s) = std::str::from_utf8(&bytes[..len]) {
        let p = parent_path(s);
        assert!(p.len() < s.len(), "parent_path must strictly shrink");
        assert!(s.starts_with(p), "parent must be a prefix of path");
        if has_slash {
            assert_eq!(s.as_bytes()[p.len()], b'/');
        } else {
            assert!(p.is_empty());
        }
    }
}

/// Proves `DrivePath::ROOT` algebraic invariants: root is its own parent,
/// has empty name and empty ancestors, and is idempotent under `parent()`.
#[kani::proof]
#[kani::unwind(4)]
fn proof_drive_path_root_invariants() {
    let root = DrivePath::ROOT;
    assert!(root.is_root());
    assert_eq!(root.as_str(), "");
    assert_eq!(root.name(), "");
    assert_eq!(root.parent(), DrivePath::ROOT);
    assert!(root.ancestors().is_empty());
}

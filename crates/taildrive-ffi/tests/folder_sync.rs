use serde::Deserialize;
use std::collections::BTreeMap;
use taildrive_ffi::{FileType, SyncAction, SyncEntry, plan_folder_sync};

type Tree = BTreeMap<String, Option<String>>;

#[derive(Deserialize)]
struct Case {
    name: String,
    local: Tree,
    remote: Tree,
    baseline: Tree,
    expected: Vec<String>,
}

fn nodes(tree: Tree) -> Vec<SyncEntry> {
    tree.into_iter()
        .map(|(path, digit)| SyncEntry {
            path,
            kind: if digit.is_some() {
                FileType::File
            } else {
                FileType::Folder
            },
            sha256: digit.map(|s| s.repeat(64)),
        })
        .collect()
}

fn label(action: SyncAction) -> String {
    match action {
        SyncAction::Upload { path } => format!("Upload {path}"),
        SyncAction::Download { path } => format!("Download {path}"),
        SyncAction::CreateLocalFolder { path } => format!("CreateLocalFolder {path}"),
        SyncAction::CreateRemoteFolder { path } => format!("CreateRemoteFolder {path}"),
        SyncAction::DeleteLocal { path } => format!("DeleteLocal {path}"),
        SyncAction::DeleteRemote { path } => format!("DeleteRemote {path}"),
        SyncAction::Conflict { path } => format!("Conflict {path}"),
    }
}

#[test]
fn shared_folder_sync_contract() {
    let cases: Vec<Case> =
        serde_json::from_str(include_str!("../../../fixtures/folder-sync.json")).unwrap();
    assert!(!cases.is_empty());
    for case in cases {
        let actions =
            plan_folder_sync(nodes(case.local), nodes(case.remote), nodes(case.baseline)).unwrap();
        assert_eq!(
            actions.into_iter().map(label).collect::<Vec<_>>(),
            case.expected,
            "{}",
            case.name
        );
    }
}
